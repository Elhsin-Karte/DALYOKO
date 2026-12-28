package com.example.dalyoko.harness.trial

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.DiffKind
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialAdoptionEntity
import com.example.dalyoko.data.local.TrialAdoptionStatuses
import com.example.dalyoko.data.local.TrialChangeTypes
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.harness.WorkspaceFiles
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** V8.1 trial cross-module integration: real TrialManager + Room + frozen baseline + sandbox + durable snapshots. */
@RunWith(AndroidJUnit4::class)
class V81TrialIntegrityIntegrationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private class Env(
        val db: AppDatabase,
        val scope: CoroutineScope,
        val ws: WorkspaceFiles,
        val workRoot: File,
        val resRoot: File,
        val cid: String,
        val mid: String,
    ) {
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
        val ws = WorkspaceFiles(File(context.cacheDir, "v81t-$tag-ws-${UUID.randomUUID()}"))
        val workRoot = File(context.cacheDir, "v81t-$tag-work-${UUID.randomUUID()}")
        val resRoot = File(context.cacheDir, "v81t-$tag-res-${UUID.randomUUID()}")
        val cid = "v81-$tag-conv"
        db.conversationDao().insert(ConversationEntity(cid, "V8.1 试做集成", "m-$tag", "deepseek-flash", 1L, 1L))
        db.messageDao().insert(MessageEntity("m-$tag", cid, null, MessageRoles.USER, "共同资料", createdAt = 1L))
        return Env(db, scope, ws, workRoot, resRoot, cid, "m-$tag")
    }

    private fun Env.withManager(executor: suspend (com.example.dalyoko.data.local.TrialBranchEntity, com.example.dalyoko.harness.TurnPlan, WorkspaceFiles) -> BranchExecResult): TrialManager =
        TrialManager(
            db = db, scope = scope, baseWorkspaceProvider = { ws },
            runBranchExecutor = executor, trialWorkRootProvider = { workRoot },
            trialResultRootProvider = { resRoot },
        )

    private fun makeBinaryBytes(size: Int, seed: Long, tagByte: Byte): ByteArray {
        val arr = ByteArray(size)
        Random(seed).nextBytes(arr)
        arr[0] = 0x50 // 'P'
        arr[1] = 0x4B // 'K'
        arr[2] = tagByte
        arr[3] = 0x00
        arr[4] = 0xFF.toByte()
        return arr
    }

    @Test
    fun bug14_largeBinaryBranchAdoptUndoAcrossBoundariesRestoresExactBytesAndChangeType(): Unit = runBlocking {
        val sizes = listOf(1024 * 1024 - 1, 1024 * 1024, 1024 * 1024 + 1, 2 * 1024 * 1024, 4 * 1024 * 1024)
        for (sz in sizes) {
            val env = newEnv("b14-$sz")
            try {
                val frozen = makeBinaryBytes(sz, 11L + sz, 0x11)
                val preA = makeBinaryBytes(sz, 22L + sz, 0x22) // target A pre-adopt own modification (NOT frozen base)
                val srcB = makeBinaryBytes(sz, 33L + sz, 0x33) // source B new binary
                env.ws.restoreBytes("bin.dat", frozen)
                val manager = env.withManager { branch, _, trialWs ->
                    trialWs.restoreBytes("bin.dat", if (branch.side == "A") preA else srcB)
                    BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
                }
                val (group, branches) = manager.createTrialGroup(env.cid, env.mid, "大文件二进制", 50_000_000L, "A任务", "B任务")
                val bA = branches.first { it.side == "A" }
                val bB = branches.first { it.side == "B" }
                manager.executeBranch(group.id, bA.id)
                manager.executeBranch(group.id, bB.id)

                val targetBeforeAdopt = manager.resolveBranchFileContent(bA.id, "bin.dat")!!
                assertTrue("目标分支 A 采用前内容应为 A 自己的二进制修改 preA", targetBeforeAdopt.contentEquals(preA))
                assertTrue(TrialChangeTypes.isBinary(env.db.trialFileChangeDao().getForPath(bA.id, "bin.dat")!!.changeType))

                val out = manager.adopt(bB.id, bA.id, "bin.dat", segmentIndices = null, confirmConflict = false)
                assertTrue("size=$sz 整文件二进制采用应成功：${out.message}", out.success)
                assertTrue(manager.resolveBranchFileContent(bA.id, "bin.dat")!!.contentEquals(srcB))

                // Cross-module Room read paths must not blow CursorWindow on multi-MiB rows either.
                val dbList = env.db.trialAdoptionDao().getByGroup(group.id)
                assertTrue(dbList.any { it.id == out.adoptionId })
                val flowList = manager.observeAdoptions(group.id).first()
                assertTrue(flowList.any { it.id == out.adoptionId })

                val undo = manager.undoAdoption(out.adoptionId!!)
                assertTrue("size=$sz 大文件二进制分支采用后必须可撤销恢复：${undo.message}", undo.success)
                val afterUndo = manager.resolveBranchFileContent(bA.id, "bin.dat")!!
                assertEquals("size=$sz 撤销后 SHA-256 必须与采用前 A 的原始字节完全一致", sha(preA), sha(afterUndo))
                assertTrue(afterUndo.contentEquals(preA))
                assertTrue("二进制行类型在撤销后不得被改成文本 MODIFIED", TrialChangeTypes.isBinary(env.db.trialFileChangeDao().getForPath(bA.id, "bin.dat")!!.changeType))
            } finally {
                env.cleanup()
            }
        }
    }

    @Test
    fun bug14_failedUndoNeverCorruptsChangeRowOrTargetBytesBeforeHashVerification(): Unit = runBlocking {
        val env = newEnv("b14-nofailwrite")
        try {
            val baseBin = makeBinaryBytes(4096, 1L, 0x11)
            val branchBin = makeBinaryBytes(4096, 2L, 0x22)
            env.ws.restoreBytes("keep.bin", baseBin)
            val manager = env.withManager { _, _, trialWs ->
                trialWs.restoreBytes("keep.bin", branchBin)
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group, branches) = manager.createTrialGroup(env.cid, env.mid, "撤销失败不毁库", 50_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            manager.executeBranch(group.id, bA.id)

            val curBytes = manager.resolveBranchFileContent(bA.id, "keep.bin")!!
            val changeBefore = env.db.trialFileChangeDao().getForPath(bA.id, "keep.bin")!!
            val snapFile = File(env.resRoot, "branch-files/${bA.id}/keep.bin")
            val snapBytesBefore = if (snapFile.isFile) snapFile.readBytes() else null

            // Synthetic adoption row claiming preHash="ffff..." with NO raw preBytes and preHunksJson="[]":
            // simulates corrupt/unrecoverable undo metadata. Undo must fail cleanly and leave ALL state untouched.
            val fakeId = UUID.randomUUID().toString()
            env.db.trialAdoptionDao().upsert(
                TrialAdoptionEntity(
                    id = fakeId, groupId = group.id, sourceBranchId = bA.id, targetBranchId = bA.id,
                    targetLabel = "试做分支 A", relativePath = "keep.bin",
                    baseHashAtAdopt = changeBefore.baseHash, preHash = "f".repeat(64), postHash = sha(curBytes),
                    preHunksJson = "[]", preBytes = null, appliedIndicesJson = "ALL",
                    status = TrialAdoptionStatuses.ACTIVE, createdAt = System.currentTimeMillis(),
                ),
            )
            val undo = manager.undoAdoption(fakeId)
            assertFalse("preHash 与可恢复内容不符时必须判撤销失败", undo.success)

            val allRowsForPath = env.db.query("SELECT COUNT(*) FROM trial_file_changes WHERE branchId = ? AND relativePath = ?", arrayOf(bA.id, "keep.bin")).use { c -> c.moveToFirst(); c.getLong(0) }
            assertEquals("撤销失败绝不能向 trial_file_changes 插入重复路径的额外行", 1L, allRowsForPath)
            val changeAfter = env.db.trialFileChangeDao().getForPath(bA.id, "keep.bin")!!
            assertEquals("撤销失败前绝不能先覆写 trial_file_changes.changeType", changeBefore.changeType, changeAfter.changeType)
            assertEquals(changeBefore.id, changeAfter.id)
            assertEquals("撤销失败不得破坏原差异 segmentsJson", changeBefore.segmentsJson, changeAfter.segmentsJson)
            assertEquals(changeBefore.baseHash, changeAfter.baseHash)
            assertTrue("目标分支解析内容必须保持原字节", curBytes.contentEquals(manager.resolveBranchFileContent(bA.id, "keep.bin")!!))
            if (snapBytesBefore != null) {
                assertTrue("分支磁盘持久快照文件也不得在失败撤销中被覆盖损坏", snapBytesBefore.contentEquals(snapFile.readBytes()))
            }
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun bug15_wholeFileConflictPreviewShowsOriginalTargetContentAndBinarySummary(): Unit = runBlocking {
        // Text conflict preview: must show LEFT_ONLY original target lines and RIGHT_ONLY incoming lines.
        val env = newEnv("b15-txt")
        try {
            env.ws.restoreBytes("doc.md", "冻结基准首行\n冻结基准第二行\n".toByteArray())
            val manager = env.withManager { _, _, trialWs ->
                trialWs.restoreBytes("doc.md", "来源B新首行\n来源B新第二行\n".toByteArray())
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group, branches) = manager.createTrialGroup(env.cid, env.mid, "整文件冲突预览", 50_000_000L, "A", "B")
            val bB = branches.first { it.side == "B" }
            manager.executeBranch(group.id, bB.id)

            // Modify base/target workspace after run so baseChanged triggers conflict preview.
            val targetCurrent = "目标当前第一行-不可丢\n目标当前第二行-要展示\n"
            env.ws.restoreBytes("doc.md", targetCurrent.toByteArray())
            val out = manager.adopt(bB.id, null, "doc.md", segmentIndices = null, confirmConflict = false)
            assertFalse(out.success)
            assertTrue(out.conflict)
            assertTrue(
                "整文件冲突预览必须包含目标原文 LEFT_ONLY 行，而不是拿空字符串做左侧：${out.conflictDiff}",
                out.conflictDiff.any { it.kind == DiffKind.LEFT_ONLY && it.text.contains("目标当前第一行-不可丢") },
            )
            assertTrue(out.conflictDiff.any { it.kind == DiffKind.RIGHT_ONLY && it.text.contains("来源B新首行") })
            assertEquals(targetCurrent, env.ws.readBytesIfExists("doc.md")!!.toString(Charsets.UTF_8))
        } finally {
            env.cleanup()
        }

        // Binary conflict preview: both sides must display real size & hash labels (not blank original).
        val envBin = newEnv("b15-bin")
        try {
            val fBase = makeBinaryBytes(120, 5L, 0x11)
            val fNew = makeBinaryBytes(260, 6L, 0x22)
            envBin.ws.restoreBytes("p.bin", fBase)
            val m2 = envBin.withManager { _, _, trialWs ->
                trialWs.restoreBytes("p.bin", fNew)
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (g2, br2) = m2.createTrialGroup(envBin.cid, envBin.mid, "二进制冲突预览", 50_000_000L, "A", "B")
            val bb = br2.first { it.side == "B" }
            m2.executeBranch(g2.id, bb.id)

            val tCur = makeBinaryBytes(333, 7L, 0x33)
            envBin.ws.restoreBytes("p.bin", tCur)
            val outB = m2.adopt(bb.id, null, "p.bin", segmentIndices = null, confirmConflict = false)
            assertTrue(outB.conflict)
            val leftJoined = outB.conflictDiff.filter { it.kind == DiffKind.LEFT_ONLY }.joinToString("\n") { it.text }
            val rightJoined = outB.conflictDiff.filter { it.kind == DiffKind.RIGHT_ONLY }.joinToString("\n") { it.text }
            assertTrue("二进制冲突预览左侧必须给出当前目标字节数与哈希：$leftJoined", leftJoined.contains("333") && leftJoined.contains(sha(tCur).take(12)))
            assertTrue("二进制冲突预览右侧必须给出来源字节数与哈希：$rightJoined", rightJoined.contains("260") && rightJoined.contains(sha(fNew).take(12)))
        } finally {
            envBin.cleanup()
        }
    }

    @Test
    fun bug16_repeatedBlocksOnModifiedTargetBranchRefuseAmbiguousWrongChapterMerge(): Unit = runBlocking {
        val env = newEnv("b16-dup")
        try {
            val baseText = "章节一\nA\nx\nB\n章节二\nA\nx\nB"
            env.ws.restoreBytes("plan.txt", baseText.toByteArray())
            val targetAContent = "前插\nA\nx\nB\n章节一\nA\nx\nB\n章节二\nA\nx\nB"
            val bSourceContent = "章节一\nA\nx\nB\n章节二\nA\ny\nB"
            val manager = env.withManager { branch, _, trialWs ->
                trialWs.restoreBytes("plan.txt", (if (branch.side == "A") targetAContent else bSourceContent).toByteArray())
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group, branches) = manager.createTrialGroup(env.cid, env.mid, "重复段落定位", 50_000_000L, "A改", "B改")
            val bA = branches.first { it.side == "A" }
            val bB = branches.first { it.side == "B" }
            manager.executeBranch(group.id, bA.id)
            manager.executeBranch(group.id, bB.id)

            val srcSegs = TrialSegmentCodec.decodeOrThrow(env.db.trialFileChangeDao().getForPath(bB.id, "plan.txt")!!.segmentsJson)
            assertEquals(1, srcSegs.size)
            assertEquals(6, srcSegs.single().baseStartLine)

            val beforeTarget = manager.resolveBranchFileContent(bA.id, "plan.txt")!!
            assertEquals(targetAContent, beforeTarget.toString(Charsets.UTF_8))

            val out = manager.adopt(bB.id, bA.id, "plan.txt", segmentIndices = listOf(0), confirmConflict = false)
            assertFalse("目标分支已插入重复 A\\nx\\B 结构、上下文存在多处匹配时不得靠 exp=6 盲改第 6 行（会错改章节一）", out.success)
            assertTrue(out.conflict)
            val afterTarget = manager.resolveBranchFileContent(bA.id, "plan.txt")!!
            assertTrue("冲突拒绝后目标分支文件必须逐字节保持不变（章节一 x 绝不能被误改成 y）", beforeTarget.contentEquals(afterTarget))

            // Positive control: unmodified workspace target == frozen base merges cleanly onto chapter 2.
            val okBaseMerge = manager.adopt(bB.id, null, "plan.txt", segmentIndices = listOf(0), confirmConflict = false)
            assertTrue("目标未偏离基准时正常按段合入必须保持可用：${okBaseMerge.message}", okBaseMerge.success)
            assertEquals(bSourceContent, env.ws.readText("plan.txt").text)
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun bug20_legacySegmentWithAmbiguousEmptyTextNeverWrittenBackToTarget(): Unit = runBlocking {
        val env = newEnv("b20-legacy")
        try {
            env.ws.restoreBytes("legacy.txt", "L1\nL2\nL3\n".toByteArray())
            val manager = env.withManager { _, _, trialWs ->
                trialWs.restoreBytes("legacy.txt", "L1\nB改\nL3\n".toByteArray())
                BranchExecResult(TrialStatuses.COMPLETED, summary = "ok")
            }
            val (group, branches) = manager.createTrialGroup(env.cid, env.mid, "旧版差异禁写", 50_000_000L, "A", "B")
            val bA = branches.first { it.side == "A" }
            val bB = branches.first { it.side == "B" }
            manager.executeBranch(group.id, bB.id)

            val targetBefore = manager.resolveBranchFileContent(bA.id, "legacy.txt")!!
            val baseHash = env.db.trialFileChangeDao().getForPath(bB.id, "legacy.txt")!!.baseHash
            val legacyJsonList = listOf(
                // Ambiguous: newText="" could be pure deletion (0 lines) or replace with 1 empty line
                """[{"index":0,"baseStartLine":1,"removedCount":1,"oldText":"L2","newText":"","anchorBefore":"L1","anchorAfter":"L3"}]""",
                // Ambiguous: trailing newline newText="新行\n" line count ambiguous in legacy string encoding
                """[{"index":0,"baseStartLine":1,"removedCount":1,"oldText":"L2","newText":"新行\n","anchorBefore":"L1","anchorAfter":"L3"}]""",
            )
            for (lj in legacyJsonList) {
                env.db.trialFileChangeDao().upsert(
                    com.example.dalyoko.data.local.TrialFileChangeEntity(
                        id = env.db.trialFileChangeDao().getForPath(bB.id, "legacy.txt")!!.id,
                        branchId = bB.id, relativePath = "legacy.txt", changeType = TrialChangeTypes.MODIFIED,
                        baseHash = baseHash, segmentsJson = lj, updatedAt = System.currentTimeMillis(),
                    ),
                )
                val out = manager.adopt(bB.id, bA.id, "legacy.txt", segmentIndices = listOf(0), confirmConflict = false)
                assertFalse("含空行/尾换行歧义的 V7.1 legacy 差异（无 oldLines/newLines）必须禁止直接按段写回：$lj", out.success)
                assertTrue("拒绝原因应明确指向历史差异行数组/空行歧义而非找不到文本：${out.message}", out.message.contains("行数组") || out.message.contains("空行") || out.message.contains("历史"))
                val afterTarget = manager.resolveBranchFileContent(bA.id, "legacy.txt")!!
                assertTrue("拒绝写回时目标分支内容必须逐字节不变", targetBefore.contentEquals(afterTarget))
            }
        } finally {
            env.cleanup()
        }
    }
}
