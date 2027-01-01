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
import com.example.dalyoko.harness.sha256Hex
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class R7WaveQTrialRedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun newDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()

    private class Env(
        val db: AppDatabase,
        val scope: CoroutineScope,
        val root: File,
        val ws: WorkspaceFiles,
        val workRoot: File,
        val resRoot: File,
        val groupId: String,
        val branch: TrialBranchEntity,
    ) {
        suspend fun close() {
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { root.deleteRecursively() }
            runCatching { db.close() }
        }

        fun freshManager(executor: suspend (TrialBranchEntity, TurnPlan, WorkspaceFiles) -> BranchExecResult): TrialManager =
            TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws }, runBranchExecutor = executor,
                trialWorkRootProvider = { workRoot }, trialResultRootProvider = { resRoot },
            )
    }

    private fun baseEnv(tag: String): Pair<AppDatabase, WorkspaceFiles> {
        val db = newDb()
        val root = File(context.cacheDir, "r7-waveQ-$tag-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(root, "ws").apply { mkdirs() })
        return db to ws
    }

    @Test
    fun t68_userDotTrialEnvJsonMustRemainByteIdenticalInBaseline(): Unit = runBlocking {
        val db = newDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = File(context.cacheDir, "r7-waveQ-t68-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(root, "ws").apply { mkdirs() })
        val resRoot = File(root, "results")
        val workRoot = File(root, "work")
        val userEnvContent = "{\"userCustom\":\"KEEP_USER_TRIAL_ENV_ORIGINAL\"}"
        try {
            ws.restoreBytes("README.md", "readme".toByteArray(Charsets.UTF_8))
            ws.restoreBytes("main.py", "print(1)".toByteArray(Charsets.UTF_8))
            ws.restoreBytes(".trial-env.json", userEnvContent.toByteArray(Charsets.UTF_8))
            val convId = "conv-t68"
            val msgId = "msg-t68"
            db.conversationDao().insert(ConversationEntity(convId, "来源", msgId, "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity(msgId, convId, null, MessageRoles.USER, "共同资料", createdAt = 1L))

            val manager = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws },
                runBranchExecutor = { _, _, _ -> BranchExecResult(outcome = TrialStatuses.COMPLETED, summary = "ok") },
                trialWorkRootProvider = { workRoot }, trialResultRootProvider = { resRoot },
            )
            val (group, _) = manager.createTrialGroup(convId, msgId, "T68", 5_000_000L, "A", "B")
            val baselineDir = File(resRoot, "baselines/${group.id}")
            val userCopy = File(baselineDir, ".trial-env.json")
            assertTrue("用户工作区的 .trial-env.json 必须作为普通用户文件保留在冻结基准中", userCopy.isFile)
            assertTrue(
                "冻结副本 .trial-env.json 必须与用户原文件逐字节一致，实际=${userCopy.readText(Charsets.UTF_8)}",
                userCopy.readText(Charsets.UTF_8) == userEnvContent,
            )
            val origInWs = ws.readBytesIfExists(".trial-env.json", 1_000_000L)?.toString(Charsets.UTF_8)
            assertTrue("用户原工作区的 .trial-env.json 也必须保持不变", origInWs == userEnvContent)

            val included = db.trialBaselineFileDao().getByGroup(group.id).filter { it.included }
            assertTrue("内部元数据不得混入用户基准文件清单", included.none { it.relativePath.startsWith(".dalyoko-internal") })
            for (row in included) {
                val f = File(baselineDir, row.relativePath)
                assertTrue("基准清单记录的文件必须存在：${row.relativePath}", f.isFile)
                assertTrue("冻结文件哈希必须与 DB 记录一致：${row.relativePath}", sha256Hex(f) == row.sha256)
            }
        } finally {
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { root.deleteRecursively() }
            runCatching { db.close() }
        }
    }

    @Test
    fun t69_missingVerifiedOldDirMustNotClaimFullRollbackOrDeleteJournal(): Unit = runBlocking {
        val db = newDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = File(context.cacheDir, "r7-waveQ-t69-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(root, "ws").apply { mkdirs() })
        val workRoot = File(root, "work")
        val resRoot = File(root, "results")
        val v0Bytes = byteArrayOf(1, 2, 3, 4, 5)
        val v1Bytes = byteArrayOf(0x00, 0xFF.toByte(), 0x7F, 0x42, 0x01, 0x02, 0x03, 0x80.toByte())
        val v2Bytes = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77)
        try {
            ws.restoreBytes("doc.bin", v0Bytes)
            val convId = "conv-t69"
            val msgId = "msg-t69"
            db.conversationDao().insert(ConversationEntity(convId, "来源", msgId, "deepseek-flash", 1L, 1L))
            db.messageDao().insert(MessageEntity(msgId, convId, null, MessageRoles.USER, "共同资料", createdAt = 1L))

            val manager1 = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws },
                runBranchExecutor = { _, _, trialWs ->
                    trialWs.restoreBytes("doc.bin", v1Bytes)
                    BranchExecResult(outcome = TrialStatuses.COMPLETED, summary = "v1 done")
                },
                trialWorkRootProvider = { workRoot }, trialResultRootProvider = { resRoot },
            )
            val (group, branches) = manager1.createTrialGroup(convId, msgId, "T69", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            val r1 = manager1.executeBranch(group.id, bA.id)
            assertTrue("前置 V1 试做必须成功", r1.status == TrialStatuses.COMPLETED)
            val bfRoot = File(resRoot, "branch-files")
            val finalDir = File(bfRoot, bA.id)
            val oldIds = db.trialFileChangeDao().getByBranch(bA.id).map { it.id }.toSet()
            val v1File = File(finalDir, "doc.bin")
            assertTrue("前置 V1 正式副本文件必须存在", v1File.isFile)
            assertTrue("前置 V1 正式副本字节应为 V1", v1File.readBytes().contentEquals(v1Bytes))

            val manager2 = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws },
                runBranchExecutor = { _, _, trialWs ->
                    trialWs.restoreBytes("doc.bin", v2Bytes)
                    BranchExecResult(outcome = TrialStatuses.COMPLETED, summary = "v2 done")
                },
                trialWorkRootProvider = { workRoot }, trialResultRootProvider = { resRoot },
            )
            manager2.snapshotSwapHookForTest = { stage ->
                if (stage == "afterDeltaDbCommit") {
                    // Simulate T69: staged V2 dir gone, old .bak missing, canonical finalDir exists with corrupted bytes.
                    bfRoot.listFiles().orEmpty()
                        .filter { it.isDirectory && (it.name.startsWith("${bA.id}.tmp-") || it.name.startsWith("${bA.id}.bak-")) }
                        .forEach { it.deleteRecursively() }
                    File(finalDir, "doc.bin").writeBytes(byteArrayOf(9, 9, 9, 9))
                    throw IOException("simulated post-commit IO failure with lost backups")
                }
            }
            try {
                manager2.executeBranch(group.id, bA.id)
            } catch (_: Exception) {
            }
            manager2.snapshotSwapHookForTest = null
            manager2.recoverOnStartup()

            val curIds = db.trialFileChangeDao().getByBranch(bA.id).map { it.id }.toSet()
            val actualBytes = File(finalDir, "doc.bin").let { if (it.isFile) it.readBytes() else ByteArray(0) }
            val branchAfter = db.trialBranchDao().get(bA.id)
            val journalFile = File(File(resRoot, "branch-file-journals"), "${bA.id}.json")

            if (curIds == oldIds) {
                assertTrue(
                    "数据库若回滚到 V1，正式目录必须确实拥有 V1 原始二进制字节，实际=${actualBytes.joinToString()}",
                    actualBytes.contentEquals(v1Bytes),
                )
            }
            assertTrue("没有可验证旧副本时恢复日志必须保留供人工核对，不得删除现场", journalFile.isFile)
            assertTrue("分支必须处于待核对 RESULT_REVIEW（实际=${branchAfter?.status}）", branchAfter?.status == TrialStatuses.RESULT_REVIEW)
            assertTrue("错误说明不得声称已回滚至上一完整版本，实际=${branchAfter?.error}", branchAfter?.error.orEmpty().contains("无法确认"))
        } finally {
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { root.deleteRecursively() }
            runCatching { db.close() }
        }
    }

    @Test
    fun t70_corruptedFrozenEnvironmentMustNotRebindToCurrentProvider(): Unit = runBlocking {
        val db = newDb()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = File(context.cacheDir, "r7-waveQ-t70-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val ws = WorkspaceFiles(File(root, "ws").apply { mkdirs() })
        val workRoot = File(root, "work")
        val resRoot = File(root, "results")
        val profileId = AtomicReference("profA")
        val model = AtomicReference("modelA")
        val demoFlag = AtomicReference(false)
        val execCalls = AtomicInteger(0)
        val convId = "conv-t70"
        val msgId = "msg-t70"
        try {
            ws.restoreBytes("doc.txt", "BASE".toByteArray(Charsets.UTF_8))
            db.conversationDao().insert(ConversationEntity(convId, "来源", msgId, "modelA", 1L, 1L))
            db.messageDao().insert(MessageEntity(msgId, convId, null, MessageRoles.USER, "共同资料", createdAt = 1L))

            val executor: suspend (TrialBranchEntity, TurnPlan, WorkspaceFiles) -> BranchExecResult = { _, _, trialWs ->
                execCalls.incrementAndGet()
                trialWs.restoreBytes("doc.txt", "CHANGED".toByteArray(Charsets.UTF_8))
                BranchExecResult(outcome = TrialStatuses.COMPLETED, summary = "done")
            }
            val manager1 = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws }, runBranchExecutor = executor,
                trialWorkRootProvider = { workRoot }, trialResultRootProvider = { resRoot },
                profileIdProvider = { profileId.get() }, modelProvider = { model.get() },
                demoModeProvider = { demoFlag.get() }, baseUrlProvider = { pid -> "https://$pid.invalid/v1/" },
                credentialVersionProvider = { "1" },
            )
            val (group, branches) = manager1.createTrialGroup(convId, msgId, "T70", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            val baselineDir = File(resRoot, "baselines/${group.id}")

            profileId.set("profB")
            model.set("modelB")
            val oldEnvFile = File(baselineDir, ".trial-env.json")
            if (oldEnvFile.isFile) oldEnvFile.writeText("{\"profileId\": \"BROKEN", Charsets.UTF_8)
            val newEnvFile = File(File(baselineDir, ".dalyoko-internal"), "environment.json")
            newEnvFile.parentFile?.mkdirs()
            newEnvFile.writeText("{\"profileId\": \"BROKEN", Charsets.UTF_8)

            val manager2 = TrialManager(
                db = db, scope = scope, baseWorkspaceProvider = { ws }, runBranchExecutor = executor,
                trialWorkRootProvider = { workRoot }, trialResultRootProvider = { resRoot },
                profileIdProvider = { profileId.get() }, modelProvider = { model.get() },
                demoModeProvider = { demoFlag.get() }, baseUrlProvider = { pid -> "https://$pid.invalid/v1/" },
                credentialVersionProvider = { "1" },
            )
            val res = manager2.executeBranch(group.id, bA.id)
            assertTrue("环境配置损坏后绝不得自动重绑当前服务商并执行分支（execCalls=${execCalls.get()}）", execCalls.get() == 0)
            assertTrue("环境配置损坏不得返回 COMPLETED（实际=${res.status}）", res.status != TrialStatuses.COMPLETED)
            assertTrue(
                "错误提示必须说明环境配置损坏（error=${res.error}）",
                res.error.orEmpty().contains("环境配置损坏") || res.error.orEmpty().contains("配置损坏"),
            )
        } finally {
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { root.deleteRecursively() }
            runCatching { db.close() }
        }
    }
}
