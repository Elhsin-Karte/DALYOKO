package com.example.dalyoko.harness.trial

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialBranchEntity
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.harness.TurnPlan
import com.example.dalyoko.harness.WorkspaceFiles
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private class R7TrialPowerLossSimErr : Error("simulated sudden power loss during trial branch snapshot swap")

@RunWith(AndroidJUnit4::class)
class R7WaveOTrialSnapshotRedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class Env(
        val db: AppDatabase,
        val scope: CoroutineScope,
        val root: File,
        val ws: WorkspaceFiles,
        val workRoot: File,
        val resRoot: File,
        val nextText: AtomicReference<String>,
        val groupId: String,
        val branch: TrialBranchEntity,
        val manager: TrialManager,
    ) {
        suspend fun close() {
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { root.deleteRecursively() }
            db.close()
        }

        fun makeFreshManager(): TrialManager = TrialManager(
            db = db,
            scope = scope,
            baseWorkspaceProvider = { ws },
            runBranchExecutor = { _, _, trialWs ->
                trialWs.restoreBytes("doc.txt", nextText.get().toByteArray(Charsets.UTF_8))
                BranchExecResult(outcome = TrialStatuses.COMPLETED, summary = "完成")
            },
            trialWorkRootProvider = { workRoot },
            trialResultRootProvider = { resRoot },
        )
    }

    private suspend fun setupTwoRunV1Env(tag: String): Pair<Env, Set<String>> {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = File(context.cacheDir, "r7-trial-o-$tag-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(root, "base-ws").apply { mkdirs() })
        val workRoot = File(root, "work")
        val resRoot = File(root, "results")
        val convId = "src-$tag-${UUID.randomUUID().toString().take(6)}"
        val msgId = "m-$tag"
        val nextText = AtomicReference("BASE_PLACEHOLDER")
        db.conversationDao().insert(ConversationEntity(convId, "试做来源", msgId, "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity(msgId, convId, null, MessageRoles.USER, "共同资料", createdAt = 1L))
        ws.restoreBytes("doc.txt", "BASE_DOC_V0".toByteArray(Charsets.UTF_8))

        val executor: suspend (TrialBranchEntity, TurnPlan, WorkspaceFiles) -> BranchExecResult = { _, _, trialWs ->
            trialWs.restoreBytes("doc.txt", nextText.get().toByteArray(Charsets.UTF_8))
            BranchExecResult(outcome = TrialStatuses.COMPLETED, summary = "第1轮完成")
        }
        val manager = TrialManager(
            db = db, scope = scope, baseWorkspaceProvider = { ws }, runBranchExecutor = executor,
            trialWorkRootProvider = { workRoot }, trialResultRootProvider = { resRoot },
        )
        val (group, branches) = manager.createTrialGroup(convId, msgId, "WaveO试做", 5_000_000L, "A指令", "B指令")
        val bA = branches.first { it.side == "A" }

        nextText.set("V1_TRIAL_CONTENT_ORIGINAL")
        val r1 = manager.executeBranch(group.id, bA.id)
        assertEquals("前置第1轮试做必须成功", TrialStatuses.COMPLETED, r1.status)
        val finalFile = File(resRoot, "branch-files/${bA.id}/doc.txt")
        assertEquals("前置第1轮持久快照文件应为 V1", "V1_TRIAL_CONTENT_ORIGINAL", finalFile.readText(Charsets.UTF_8))
        val oldIds = db.trialFileChangeDao().getByBranch(bA.id).map { it.id }.toSet()
        assertTrue(oldIds.isNotEmpty())
        val env = Env(db, scope, root, ws, workRoot, resRoot, nextText, group.id, bA, manager)
        nextText.set("V2_TRIAL_CONTENT_NEW")
        return env to oldIds
    }

    @Test
    fun n84_preDbCommitFailureKeepsCompleteV1BaselineControl(): Unit = runBlocking {
        val (env, oldIds) = setupTwoRunV1Env("pre")
        try {
            env.manager.snapshotSwapHookForTest = { stage ->
                if (stage == "beforeDeltaDbCommit") throw IOException("injected pre-DB staging failure")
            }
            val after = env.manager.executeBranch(env.groupId, env.branch.id)
            env.manager.snapshotSwapHookForTest = null

            val curIds = env.db.trialFileChangeDao().getByBranch(env.branch.id).map { it.id }.toSet()
            assertEquals("数据库提交前失败时 DB 增量行必须保持 V1 不变", oldIds, curIds)
            val finalFile = File(env.resRoot, "branch-files/${env.branch.id}/doc.txt")
            assertEquals("数据库提交前失败时正式快照目录必须保持 V1 完整", "V1_TRIAL_CONTENT_ORIGINAL", finalFile.readText(Charsets.UTF_8))
            assertEquals(TrialStatuses.COMPLETED != after.status, true)
            val resolved = env.manager.resolveBranchFileContent(env.branch.id, "doc.txt")?.toString(Charsets.UTF_8)
            assertEquals("resolveBranchFileContent 读取到的仍应为完整 V1 内容", "V1_TRIAL_CONTENT_ORIGINAL", resolved)
        } finally {
            env.manager.snapshotSwapHookForTest = null
            env.close()
        }
    }

    @Test
    fun t55_postDbCommitSnapshotWriteFailureNoMixedDbV2FileV1(): Unit = runBlocking {
        val (env, oldIds) = setupTwoRunV1Env("t55")
        try {
            env.manager.snapshotSwapHookForTest = { stage ->
                if (stage == "afterDeltaDbCommit") throw IOException("simulated disk write failure after DB delta commit")
            }
            val after = env.manager.executeBranch(env.groupId, env.branch.id)
            env.manager.snapshotSwapHookForTest = null

            val curIds = env.db.trialFileChangeDao().getByBranch(env.branch.id).map { it.id }.toSet()
            val finalFile = File(env.resRoot, "branch-files/${env.branch.id}/doc.txt")
            assertTrue("正式持久快照文件不得缺失", finalFile.isFile)
            val actualText = finalFile.readText(Charsets.UTF_8)
            val dbIsOldV1 = curIds == oldIds
            val expectedTextForDb = if (dbIsOldV1) "V1_TRIAL_CONTENT_ORIGINAL" else "V2_TRIAL_CONTENT_NEW"
            assertEquals(
                "T55: DB 增量与正式持久快照必须属于同一版本，禁止 DB=V2 而持久目录仍为 V1 的跨存储混合（dbIsOldV1=$dbIsOldV1, branchStatus=${after.status}, delta=${after.error}）",
                expectedTextForDb, actualText,
            )
            assertTrue(
                "T55: 写持久副本失败或中断后分支必须进入待核对/失败状态而非 COMPLETED（实际=${after.status}）",
                after.status == TrialStatuses.RESULT_REVIEW || after.status == TrialStatuses.FAILED,
            )
        } finally {
            env.manager.snapshotSwapHookForTest = null
            env.close()
        }
    }

    @Test
    fun t56_powerLossAfterOldDirMovedStartupRecoversConsistentAndIdempotent(): Unit = runBlocking {
        val (env, oldIds) = setupTwoRunV1Env("t56")
        try {
            val bfRoot = File(env.resRoot, "branch-files")
            val finalDir = File(bfRoot, env.branch.id)
            env.manager.snapshotSwapHookForTest = { stage ->
                if (stage == "afterDeltaDbCommit") {
                    // Simulate real crash right after old final renamed to .bak (before tmp -> final rename).
                    val bak = File(bfRoot, "${env.branch.id}.bak-sim56")
                    val tmp = File(bfRoot, "${env.branch.id}.tmp-sim56")
                    finalDir.renameTo(bak)
                    tmp.mkdirs()
                    File(tmp, "doc.txt").writeText("V2_TRIAL_CONTENT_NEW", Charsets.UTF_8)
                    throw R7TrialPowerLossSimErr()
                }
            }
            var caught: Throwable? = null
            try {
                env.manager.executeBranch(env.groupId, env.branch.id)
            } catch (t: Throwable) {
                caught = t
            } finally {
                env.manager.snapshotSwapHookForTest = null
            }
            assertTrue("模拟断电 Error 必须穿透 executeBranch 到达调用方（实际=$caught）", caught is R7TrialPowerLossSimErr)

            val manager2 = env.makeFreshManager()
            manager2.recoverOnStartup()
            val idsAfterFirst = env.db.trialFileChangeDao().getByBranch(env.branch.id).map { it.id }.toSet()
            val textAfterFirst = File(finalDir, "doc.txt").let { if (it.isFile) it.readText(Charsets.UTF_8) else "<MISSING>" }
            val secondRunReturned = manager2.recoverOnStartup()
            val idsAfterSecond = env.db.trialFileChangeDao().getByBranch(env.branch.id).map { it.id }.toSet()
            val textAfterSecond = File(finalDir, "doc.txt").let { if (it.isFile) it.readText(Charsets.UTF_8) else "<MISSING>" }

            assertTrue("T56: 启动恢复后正式目录 branch-files/<id> 必须存在可读取（不能只剩 .bak/.tmp 孤儿目录）", finalDir.isDirectory)
            val leftovers = bfRoot.listFiles().orEmpty().filter { it.name.startsWith("${env.branch.id}.bak-") || it.name.startsWith("${env.branch.id}.tmp-") }
            assertTrue("T56: 成功恢复后不得残留未处理的 .bak/.tmp 孤儿目录（残留=$leftovers）", leftovers.isEmpty())
            val expectedText = if (idsAfterFirst == oldIds) "V1_TRIAL_CONTENT_ORIGINAL" else "V2_TRIAL_CONTENT_NEW"
            assertEquals("T56: 恢复后正式快照文件版本必须与 DB 增量版本一致（DB=${if (idsAfterFirst == oldIds) "V1" else "V2"}）", expectedText, textAfterFirst)
            assertEquals("连续执行两次恢复第二次不得破坏第一次结果（文件内容不变）", textAfterFirst, textAfterSecond)
            assertEquals("连续执行两次恢复第二次不得改变 DB 增量行", idsAfterFirst, idsAfterSecond)
            assertNotNull(secondRunReturned)
            assertEquals("重启恢复后试做分支必须标记为待核对 RESULT_REVIEW 而非自动视为成功", TrialStatuses.RESULT_REVIEW, env.db.trialBranchDao().get(env.branch.id)?.status)
        } finally {
            env.manager.snapshotSwapHookForTest = null
            env.close()
        }
    }

    @Test
    fun t57_powerLossAfterNewDirMovedBeforeBackupCleanupStartupKeepsV2AndCleansLeftovers(): Unit = runBlocking {
        val (env, oldIds) = setupTwoRunV1Env("t57")
        try {
            val bfRoot = File(env.resRoot, "branch-files")
            val finalDir = File(bfRoot, env.branch.id)
            env.manager.snapshotSwapHookForTest = { stage ->
                if (stage == "afterDeltaDbCommit") {
                    // Simulate crash after tmp renamed to final, before old backup cleanup.
                    val bak = File(bfRoot, "${env.branch.id}.bak-sim57")
                    finalDir.renameTo(bak)
                    finalDir.mkdirs()
                    File(finalDir, "doc.txt").writeText("V2_TRIAL_CONTENT_NEW", Charsets.UTF_8)
                    throw R7TrialPowerLossSimErr()
                }
            }
            var caught: Throwable? = null
            try {
                env.manager.executeBranch(env.groupId, env.branch.id)
            } catch (t: Throwable) {
                caught = t
            } finally {
                env.manager.snapshotSwapHookForTest = null
            }
            assertTrue("模拟断电 Error 必须向上传播（实际=$caught）", caught is R7TrialPowerLossSimErr)

            val manager2 = env.makeFreshManager()
            manager2.recoverOnStartup()
            val idsAfter1 = env.db.trialFileChangeDao().getByBranch(env.branch.id).map { it.id }.toSet()
            val text1 = File(finalDir, "doc.txt").let { if (it.isFile) it.readText(Charsets.UTF_8) else "<MISSING>" }
            manager2.recoverOnStartup()
            val idsAfter2 = env.db.trialFileChangeDao().getByBranch(env.branch.id).map { it.id }.toSet()
            val text2 = File(finalDir, "doc.txt").let { if (it.isFile) it.readText(Charsets.UTF_8) else "<MISSING>" }

            assertTrue("T57: 正式目录必须存在", finalDir.isDirectory)
            assertEquals("T57: 新目录已落位且 DB 已提交 V2 时恢复必须保留有效 V2 内容", "V2_TRIAL_CONTENT_NEW", text1)
            assertEquals("DB 应仍为已提交的新增量版本（非旧 V1）", false, idsAfter1 == oldIds)
            val leftovers = bfRoot.listFiles().orEmpty().filter { it.name.startsWith("${env.branch.id}.bak-") || it.name.startsWith("${env.branch.id}.tmp-") }
            assertTrue("T57: 确认新正式版本有效后遗留 .bak 旧目录必须被清理（残留=$leftovers）", leftovers.isEmpty())
            assertEquals("第二次恢复不得改变已识别的有效文件", text1, text2)
            assertEquals("第二次恢复不得改变 DB 增量", idsAfter1, idsAfter2)
            assertEquals(TrialStatuses.RESULT_REVIEW, env.db.trialBranchDao().get(env.branch.id)?.status)
        } finally {
            env.manager.snapshotSwapHookForTest = null
            env.close()
        }
    }
}
