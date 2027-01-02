package com.example.dalyoko.harness.trial

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.backup.FullMigrationEngine
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.harness.WorkspaceFiles
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MigrationAndAdoptSafetyRedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha256Hex(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b)
        .joinToString("") { "%02x".format(it) }

    @Test
    fun legacyMarkerMissingBackupDirNeverDeletesOriginalWorkspaceFile(): Unit = runBlocking {
        val root = File(context.cacheDir, "mig-keep-" + UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        try {
            val orig = "ORIGINAL_UNTOUCHED_KEEP_ME"
            val keepFile = File(root, "workspace/keep.md")
            keepFile.parentFile!!.mkdirs()
            keepFile.writeText(orig, Charsets.UTF_8)
            val marker = File(root, ".dalyoko-full-mig-pending.json")
            marker.writeText(
                JSONObject()
                    .put("backupName", "workspace-pre-migration-backup-missing01")
                    .put("hadEmptyWs", false)
                    .put("dbCommitted", false)
                    .put("wsShas", JSONObject().put("keep.md", sha256Hex(orig.toByteArray(Charsets.UTF_8))))
                    .toString(),
                Charsets.UTF_8,
            )
            assertTrue("前置：备份目录确实不存在", !File(root, "workspace-pre-migration-backup-missing01").exists())
            FullMigrationEngine.recoverInterruptedDefaultWorkspaceIfNeeded(root) { false }
            assertTrue("备份目录不存在时原工作区 keep.md 不得被删除（无备份可恢复）", keepFile.isFile)
            assertEquals("原文件内容必须逐字保留", orig, keepFile.readText(Charsets.UTF_8))
            assertTrue("原默认工作区目录不得被误删", File(root, "workspace").isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    private class AdoptEnv(
        val db: AppDatabase,
        val scope: CoroutineScope,
        val ws: WorkspaceFiles,
        val workRoot: File,
        val resRoot: File,
    ) {
        fun cleanup() {
            scope.cancel()
            db.close()
            ws.root.deleteRecursively()
            workRoot.deleteRecursively()
            resRoot.deleteRecursively()
        }
    }

    private suspend fun newAdoptEnv(tag: String): AdoptEnv {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ws = WorkspaceFiles(File(context.cacheDir, "mga-" + tag + "-ws-" + UUID.randomUUID().toString().take(8)))
        val workRoot = File(context.cacheDir, "mga-" + tag + "-work-" + UUID.randomUUID().toString().take(8))
        val resRoot = File(context.cacheDir, "mga-" + tag + "-res-" + UUID.randomUUID().toString().take(8))
        db.conversationDao().insert(ConversationEntity("conv-" + tag, "s", "m-" + tag, "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity("m-" + tag, "conv-" + tag, null, MessageRoles.USER, "src", createdAt = 1L))
        return AdoptEnv(db, scope, ws, workRoot, resRoot)
    }

    @Test
    fun branchAdoptRollbackDoesNotOverwriteConcurrentV3Snapshot(): Unit = runBlocking {
        val tag = "t1"
        val env = newAdoptEnv(tag)
        env.ws.restoreBytes("doc.md", "BASE_DOC".toByteArray(Charsets.UTF_8))
        var bAId = ""
        try {
            val manager = TrialManager(
                db = env.db, scope = env.scope, baseWorkspaceProvider = { env.ws },
                runBranchExecutor = { br, _, trialWs ->
                    val body = if (br.side == "B") "FROM_BRANCH_B_NEW" else "BRANCH_A_PRE"
                    trialWs.restoreBytes("doc.md", body.toByteArray(Charsets.UTF_8))
                    BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
                },
                trialWorkRootProvider = { env.workRoot },
                trialResultRootProvider = { env.resRoot },
                adoptAfterWriteBeforeCommitHook = {
                    val f = File(File(env.resRoot, "branch-files"), bAId + "/doc.md")
                    f.writeText("V3_THIRD_PARTY_EDIT", Charsets.UTF_8)
                    throw IllegalStateException("injected failure after concurrent edit")
                },
            )
            val (group, branches) = manager.createTrialGroup("conv-" + tag, "m-" + tag, "T", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            val bB = branches.first { it.side == "B" }
            bAId = bA.id
            manager.executeBranch(group.id, bA.id)
            manager.executeBranch(group.id, bB.id)
            val out = manager.adopt(bB.id, bA.id, "doc.md", segmentIndices = null, confirmConflict = true)
            assertTrue("采用异常且回滚未确认时应 success=false，实际=" + out.message, !out.success)
            val snap = File(File(env.resRoot, "branch-files"), bA.id + "/doc.md")
            assertTrue("分支快照目录里的第三方并发写入 V3 绝不可被回滚无条件覆盖丢失，实测=" + snap.readText(Charsets.UTF_8), snap.isFile && snap.readText(Charsets.UTF_8) == "V3_THIRD_PARTY_EDIT")
            assertTrue("提示应如实说明未擅自覆盖当前内容并转待核对，实际=" + out.message, out.message.contains("未擅自覆盖当前内容"))
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun normalBranchAdoptRollbackRestoresPreBytesPositiveControl(): Unit = runBlocking {
        val tag = "ctrl1"
        val env = newAdoptEnv(tag)
        env.ws.restoreBytes("doc.md", "BASE_DOC".toByteArray(Charsets.UTF_8))
        try {
            val manager = TrialManager(
                db = env.db, scope = env.scope, baseWorkspaceProvider = { env.ws },
                runBranchExecutor = { br, _, trialWs ->
                    val body = if (br.side == "B") "FROM_BRANCH_B_NEW" else "BRANCH_A_PRE"
                    trialWs.restoreBytes("doc.md", body.toByteArray(Charsets.UTF_8))
                    BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
                },
                trialWorkRootProvider = { env.workRoot },
                trialResultRootProvider = { env.resRoot },
                adoptAfterWriteBeforeCommitHook = {
                    throw IllegalStateException("injected failure without external edit")
                },
            )
            val (group, branches) = manager.createTrialGroup("conv-" + tag, "m-" + tag, "T", 5_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            val bB = branches.first { it.side == "B" }
            manager.executeBranch(group.id, bA.id)
            manager.executeBranch(group.id, bB.id)
            val preText = File(File(env.resRoot, "branch-files"), bA.id + "/doc.md").readText(Charsets.UTF_8)
            val out = manager.adopt(bB.id, bA.id, "doc.md", segmentIndices = null, confirmConflict = true)
            assertTrue("无外部改动时自动回滚应成功恢复原内容，实际=" + out.message, !out.success && out.message.contains("已自动恢复"))
            val snap = File(File(env.resRoot, "branch-files"), bA.id + "/doc.md")
            assertEquals(preText, snap.readText(Charsets.UTF_8))
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun legacyEmptyShasMarkerWithoutBundleFilesStillCleansMarkerPositiveControl(): Unit = runBlocking {
        val root = File(context.cacheDir, "mig-ctrl-" + UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        try {
            val f = File(root, "workspace/unrelated.txt")
            f.parentFile!!.mkdirs()
            f.writeText("KEEP_UNRELATED", Charsets.UTF_8)
            val marker = File(root, ".dalyoko-full-mig-pending.json")
            marker.writeText(
                JSONObject()
                    .put("backupName", "workspace-pre-migration-backup-none02")
                    .put("hadEmptyWs", false)
                    .put("dbCommitted", false)
                    .put("wsShas", JSONObject())
                    .toString(),
                Charsets.UTF_8,
            )
            val ret = FullMigrationEngine.recoverInterruptedDefaultWorkspaceIfNeeded(root) { false }
            assertTrue(ret)
            assertTrue(!marker.exists())
            assertEquals("KEEP_UNRELATED", f.readText(Charsets.UTF_8))
        } finally {
            root.deleteRecursively()
        }
    }
}
