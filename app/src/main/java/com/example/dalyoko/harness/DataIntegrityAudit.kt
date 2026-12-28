package com.example.dalyoko.harness

import androidx.room.withTransaction
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.harness.trial.TrialSegmentCodec
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object AuditSeverities {
    const val PASS = "PASS"
    const val WARN = "WARN"
    const val ISSUE = "ISSUE"
}

data class DataIntegrityCheckResult(
    val key: String,
    val title: String,
    val severity: String,
    val count: Int,
    val summary: String,
    val detail: String = "",
)

data class DataIntegrityAuditReport(
    val checkedAt: Long,
    val results: List<DataIntegrityCheckResult>,
    val readOnlyNote: String,
    val startedAt: Long = checkedAt,
    val finishedAt: Long = checkedAt,
    val activeTasksDuringAudit: Int = 0,
    val checkedRecordCount: Int = 0,
    val consistentReadTransaction: Boolean = false,
) {
    val hasIssues: Boolean get() = results.any { it.severity == AuditSeverities.ISSUE }

    fun toPlainText(): String = buildString {
        appendLine("DALЁKO 数据完整性自检报告 · checkedAt=$checkedAt")
        appendLine("一致性读事务=$consistentReadTransaction · 开始=$startedAt · 结束=$finishedAt · 自检时活跃任务=$activeTasksDuringAudit · 检查记录数≈$checkedRecordCount")
        appendLine(readOnlyNote)
        for (r in results) {
            appendLine("[${r.severity}] ${r.title}（计数 ${r.count}）：${r.summary}" + if (r.detail.isNotBlank()) " — ${r.detail}" else "")
        }
    }
}

/**
 * Explicit user-confirmed maintenance action (invoked ONLY after user taps confirm in dialog):
 * runs ONLY existing safe non-destructive reconciliation routines — never touches message rows or file contents,
 * never calls any model, never auto-releases active in-flight budget holds.
 * Returns Pair(staleBudgetHoldsMovedToPendingReview, fileOperationRowsReconciled).
 */
suspend fun performConfirmedMaintenance(
    db: AppDatabase,
    budgetGate: com.example.dalyoko.data.budget.BudgetGate,
): Pair<Int, Int> = withContext(Dispatchers.IO) {
    val staleBudget = budgetGate.recoverStaleReservations()
    val opsReconciled = com.example.dalyoko.harness.FileOperationRecovery(db).recover()
    staleBudget to opsReconciled
}

/**
 * Read-only data integrity self-check (8 dimensions). Database structural checks run inside ONE consistent read transaction;
 * filesystem attachment existence checks run outside the transaction. Never mutates any row, preference or file.
 */
class DataIntegrityAudit(private val db: AppDatabase) {
    companion object {
        const val READ_ONLY_NOTE = "本自检仅执行只读查询与文件存在性检查，未修改任何数据库记录或文件。如需修复，请前往对应功能页面由你确认后操作。"
    }

    private fun queryCount(sql: String, args: Array<Any?> = emptyArray()): Int =
        db.openHelper.writableDatabase.query(sql, args).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    private class TxBundle(
        val results: MutableList<DataIntegrityCheckResult>,
        val attachmentPairs: List<Pair<String, String>>,
        val activeTasks: Int,
        val checkedRecords: Int,
    )

    suspend fun runAudit(deepSnapshotHashCheck: Boolean = true): DataIntegrityAuditReport = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val bundle = db.withTransaction {
            val results = ArrayList<DataIntegrityCheckResult>(8)
            var inspected = 0

            // 1. Message tree orphans + cross-conversation parent links + broken conversation currentLeafId pointers.
            run {
                val orphanParents = queryCount(
                    "SELECT COUNT(*) FROM messages m WHERE m.parentId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM messages p WHERE p.id = m.parentId)",
                )
                val crossConvParents = queryCount(
                    "SELECT COUNT(*) FROM messages m WHERE m.parentId IS NOT NULL AND EXISTS (SELECT 1 FROM messages p WHERE p.id = m.parentId) AND NOT EXISTS (SELECT 1 FROM messages p WHERE p.id = m.parentId AND p.conversationId = m.conversationId)",
                )
                val badLeaves = queryCount(
                    "SELECT COUNT(*) FROM conversations c WHERE c.currentLeafId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = c.currentLeafId AND m.conversationId = c.id)",
                )
                val total = orphanParents + crossConvParents + badLeaves
                results += DataIntegrityCheckResult(
                    key = "messages", title = "消息树孤立节点与叶指针",
                    severity = if (total == 0) AuditSeverities.PASS else AuditSeverities.ISSUE,
                    count = total,
                    summary = if (total == 0) "父节点引用（含同会话归属）与会话当前叶指针均完整"
                    else "父节点不存在 $orphanParents 条，跨会话父节点 $crossConvParents 条，叶指针失效/跨会话 $badLeaves 个",
                    detail = "其中跨会话父节点 $crossConvParents 条；不会自动删除或改接消息，请在对应会话内分支/重建对话处理",
                )
            }

            // 2. Parent-chain cycle detection: iterative 3-color marking, O(n) time and O(n) memory (never recursion).
            run {
                val parentOf = HashMap<String, String?>()
                db.openHelper.writableDatabase.query("SELECT id, parentId FROM messages", emptyArray<Any?>()).use { c ->
                    while (c.moveToNext()) {
                        val pid = if (c.isNull(1)) null else c.getString(1)
                        parentOf[c.getString(0)] = pid
                    }
                }
                inspected += parentOf.size
                val state = HashMap<String, Byte>(parentOf.size * 2)
                val cycleIds = HashSet<String>()
                for (startId in parentOf.keys) {
                    if (state.containsKey(startId)) continue
                    val pathIds = ArrayList<String>()
                    val posInPath = HashMap<String, Int>()
                    var cur: String? = startId
                    while (cur != null && parentOf.containsKey(cur)) {
                        val st = state[cur]
                        if (st != null && st.toInt() == 2) break
                        if (st != null && st.toInt() == 1) {
                            val idx = posInPath[cur]
                            if (idx != null) {
                                for (j in idx until pathIds.size) cycleIds.add(pathIds[j])
                            }
                            break
                        }
                        state[cur] = 1
                        posInPath[cur] = pathIds.size
                        pathIds.add(cur)
                        cur = parentOf[cur]
                    }
                    for (id in pathIds) state[id] = 2
                }
                val cycleCount = cycleIds.size
                results += DataIntegrityCheckResult(
                    key = "message_cycles", title = "消息树父链环路检测",
                    severity = if (cycleCount == 0) AuditSeverities.PASS else AuditSeverities.ISSUE,
                    count = cycleCount,
                    summary = if (cycleCount == 0) "未检测到消息父链环路（迭代三色标记 O(n) 检查）"
                    else "发现 $cycleCount 条消息参与父链循环引用（含自环/多节点环）",
                    detail = "环路消息会影响上下文重建；本自检不修改任何消息，请从分支树导出/另建干净分支",
                )
            }

            // Read attachments metadata inside transaction; check filesystem OUTSIDE transaction after commit.
            val attachmentPairs = ArrayList<Pair<String, String>>()
            run {
                db.openHelper.writableDatabase.query(
                    "SELECT fileName, localPath FROM attachments WHERE localPath IS NOT NULL AND localPath != ''",
                    emptyArray<Any?>(),
                ).use { c ->
                    while (c.moveToNext()) {
                        attachmentPairs += (c.getString(0) ?: "") to (c.getString(1) ?: "")
                    }
                }
                inspected += attachmentPairs.size
            }

            // 3. File pre-write snapshot recoverability: structural non-null + optional byte hash/size integrity.
            run {
                val nullBlobs = queryCount("SELECT COUNT(*) FROM file_snapshots WHERE existedBefore = 1 AND content IS NULL")
                var badHashOrSize = 0
                if (deepSnapshotHashCheck) {
                    val firstOpPreHash = HashMap<String, String>()
                    db.openHelper.writableDatabase.query(
                        "SELECT runId, relativePath, preHash FROM file_operations WHERE preHash IS NOT NULL ORDER BY createdAt ASC, rowid ASC",
                        emptyArray<Any?>(),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val key = c.getString(0) + "\u0000" + c.getString(1)
                            if (!firstOpPreHash.containsKey(key)) firstOpPreHash[key] = c.getString(2)
                        }
                    }
                    db.openHelper.writableDatabase.query(
                        "SELECT runId, relativePath, existedBefore, content, originalSha256, originalSizeBytes FROM file_snapshots",
                        emptyArray<Any?>(),
                    ).use { c ->
                        while (c.moveToNext()) {
                            inspected++
                            val existed = c.getInt(2) == 1
                            if (c.isNull(3)) continue // counted by nullBlobs when existedBefore=true
                            val bytes = c.getBlob(3)
                            val sha = sha256HexBytes(bytes)
                            val storedSha = if (c.isNull(4)) null else c.getString(4)
                            val storedSize = if (c.isNull(5)) null else c.getLong(5)
                            val opPreHash = firstOpPreHash[c.getString(0) + "\u0000" + c.getString(1)]
                            val expectSha = storedSha ?: opPreHash
                            var mismatch = false
                            if (expectSha != null && expectSha != sha) mismatch = true
                            if (storedSize != null && storedSize != bytes.size.toLong()) mismatch = true
                            if (opPreHash != null && opPreHash != sha) mismatch = true
                            if (existed && mismatch) badHashOrSize++
                        }
                    }
                }
                val total = nullBlobs + badHashOrSize
                results += DataIntegrityCheckResult(
                    key = "file_snapshots", title = "文件写前快照可恢复性",
                    severity = if (total == 0) AuditSeverities.PASS else AuditSeverities.ISSUE,
                    count = total,
                    summary = if (total == 0) {
                        if (deepSnapshotHashCheck) "所有快照结构完整，且字节长度与 SHA-256 哈希均通过校验"
                        else "所有已存在文件的写前快照均保留原始字节（快速模式：仅结构检查）"
                    } else "缺少原始字节 $nullBlobs 条，快照哈希/长度不一致（已损坏）$badHashOrSize 条",
                    detail = if (!deepSnapshotHashCheck) "深度哈希模式（默认开启）可进一步校验快照字节是否被篡改"
                    else "快照损坏项已禁止回滚覆盖或导出副本；可在运行记录中另选有效版本",
                )
            }

            // 4. Budget ledger unsettled reservations / pending review.
            run {
                val reserved = queryCount("SELECT COUNT(*) FROM usage_ledger_entries WHERE settlementState = 'RESERVED'")
                val pendingReview = queryCount("SELECT COUNT(*) FROM usage_ledger_entries WHERE settlementState = 'PENDING_REVIEW'")
                val total = reserved + pendingReview
                results += DataIntegrityCheckResult(
                    key = "budget", title = "预算账本未结算记录",
                    severity = if (total == 0) AuditSeverities.PASS else AuditSeverities.WARN,
                    count = total,
                    summary = if (total == 0) "无残留预留或未核对结算记录" else "预留未结算 $reserved 条，待核对 $pendingReview 条",
                    detail = "预留计入预算占用；可在设置-用量与预算中核对结算或释放",
                )
            }

            // 5. Abnormal run/branch/adoption/snapshot states.
            val activeTasks: Int
            run {
                val runningRuns = queryCount("SELECT COUNT(*) FROM agent_runs WHERE status IN ('RUNNING', 'WAITING')")
                activeTasks = runningRuns
                val runningBranches = queryCount("SELECT COUNT(*) FROM trial_branches WHERE status = 'RUNNING'")
                val preparedAdoptions = queryCount("SELECT COUNT(*) FROM trial_adoptions WHERE status = 'PREPARED'")
                val unsettledOps = queryCount("SELECT COUNT(*) FROM file_operations WHERE commitState IN ('PREPARED', 'PENDING_REVIEW')")
                val total = runningRuns + runningBranches + preparedAdoptions + unsettledOps
                results += DataIntegrityCheckResult(
                    key = "runs_state", title = "历史任务与运行状态",
                    severity = if (total == 0) AuditSeverities.PASS else AuditSeverities.WARN,
                    count = total,
                    summary = if (total == 0) "无运行中残留或未完结写操作记录"
                    else "运行中 run $runningRuns、运行中试做分支 $runningBranches、待收尾采用 $preparedAdoptions、未完结文件写操作 $unsettledOps",
                    detail = "若当前确有正在执行的任务属正常；若无任务执行可重启应用触发启动对账（不会自动重跑扣费）",
                )
            }

            // 6. Trial diff segments JSON full decode.
            run {
                var badDiffs = 0
                db.openHelper.writableDatabase.query("SELECT segmentsJson FROM trial_file_changes", emptyArray<Any?>()).use { c ->
                    while (c.moveToNext()) {
                        inspected++
                        val raw = c.getString(0) ?: ""
                        if (runCatching { TrialSegmentCodec.decodeOrThrow(raw) }.isFailure) badDiffs++
                    }
                }
                results += DataIntegrityCheckResult(
                    key = "segments", title = "试做差异记录完整解码",
                    severity = if (badDiffs == 0) AuditSeverities.PASS else AuditSeverities.ISSUE,
                    count = badDiffs,
                    summary = if (badDiffs == 0) "所有文件差异 segmentsJson 均可严格解码" else "有 $badDiffs 条差异记录 JSON 损坏或结构非法（采用时已禁止写回）",
                    detail = "可重新运行对应试做分支生成新的差异记录",
                )
            }

            // 7. Acceptance condition integrity and spec-run linkage.
            run {
                val orphanSpecs = queryCount(
                    "SELECT COUNT(*) FROM run_acceptance_specs s WHERE NOT EXISTS (SELECT 1 FROM agent_runs r WHERE r.id = s.runId)",
                )
                var badConditions = 0
                db.openHelper.writableDatabase.query("SELECT conditionJson FROM run_expected_artifacts", emptyArray<Any?>()).use { c ->
                    while (c.moveToNext()) {
                        inspected++
                        if (!isAcceptanceConditionValid(c.getString(0) ?: "")) badConditions++
                    }
                }
                val total = badConditions + orphanSpecs
                results += DataIntegrityCheckResult(
                    key = "acceptance_conditions", title = "验收条件完整性",
                    severity = if (total == 0) AuditSeverities.PASS else AuditSeverities.ISSUE,
                    count = total,
                    summary = if (total == 0) "所有验收条件 JSON 完整且验收规范关联有效运行记录"
                    else "损坏/非法验收条件 $badConditions 项，孤立验收规范 $orphanSpecs 条",
                    detail = "条件损坏项在验收页显示「条件损坏」，不会自动通过或自动补缺；请重新确认预期成果",
                )
            }

            TxBundle(results, attachmentPairs, activeTasks, inspected)
        }

        // Filesystem existence check outside DB transaction; insert as dimension #2 to keep familiar ordering.
        var missing = 0
        val samples = ArrayList<String>(5)
        for ((name, path) in bundle.attachmentPairs) {
            val ok = runCatching { File(path).isFile }.getOrDefault(false)
            if (!ok) {
                missing++
                if (samples.size < 5) samples.add(name.ifBlank { path.substringAfterLast('/') })
            }
        }
        bundle.results.add(
            1,
            DataIntegrityCheckResult(
                key = "attachments", title = "附件本地文件存在性",
                severity = if (missing == 0) AuditSeverities.PASS else AuditSeverities.ISSUE,
                count = missing,
                summary = if (missing == 0) "所有登记本地路径的附件文件均存在" else "有 $missing 条附件记录的本地文件已不存在",
                detail = if (samples.isEmpty()) "" else "缺失示例：" + samples.joinToString("、") { it.take(40) },
            ),
        )

        val finishedAt = System.currentTimeMillis()
        DataIntegrityAuditReport(
            checkedAt = finishedAt, results = bundle.results, readOnlyNote = READ_ONLY_NOTE,
            startedAt = startedAt, finishedAt = finishedAt, activeTasksDuringAudit = bundle.activeTasks,
            checkedRecordCount = bundle.checkedRecords, consistentReadTransaction = true,
        )
    }
}
