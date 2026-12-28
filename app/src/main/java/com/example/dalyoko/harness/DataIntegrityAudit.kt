package com.example.dalyoko.harness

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
) {
    val hasIssues: Boolean get() = results.any { it.severity == AuditSeverities.ISSUE }

    fun toPlainText(): String = buildString {
        appendLine("DALЁKO 数据完整性自检报告 · checkedAt=$checkedAt")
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
 * Read-only data integrity self-check. Executes ONLY SELECT queries and file existence checks.
 * Never mutates any database row, preference or file; repair actions are left for explicit user-confirmed flows.
 */
class DataIntegrityAudit(private val db: AppDatabase) {
    companion object {
        const val READ_ONLY_NOTE = "本自检仅执行只读查询与文件存在性检查，未修改任何数据库记录或文件。如需修复，请前往对应功能页面由你确认后操作。"
    }

    private fun queryCount(sql: String, args: Array<Any?> = emptyArray()): Int =
        db.openHelper.readableDatabase.query(sql, args).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    suspend fun runAudit(): DataIntegrityAuditReport = withContext(Dispatchers.IO) {
        val results = ArrayList<DataIntegrityCheckResult>(7)

        // 1. Message tree orphans (dangling parent IDs) and broken conversation currentLeafId pointers.
        run {
            val orphanParents = queryCount(
                "SELECT COUNT(*) FROM messages m WHERE m.parentId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM messages p WHERE p.id = m.parentId)",
            )
            val badLeaves = queryCount(
                "SELECT COUNT(*) FROM conversations c WHERE c.currentLeafId IS NOT NULL AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.id = c.currentLeafId AND m.conversationId = c.id)",
            )
            val total = orphanParents + badLeaves
            results += DataIntegrityCheckResult(
                key = "messages", title = "消息树孤立节点与叶指针",
                severity = if (total == 0) AuditSeverities.PASS else AuditSeverities.ISSUE,
                count = total,
                summary = if (total == 0) "父节点引用与会话当前叶指针均完整" else "发现 $orphanParents 条父节点不存在，$badLeaves 个会话叶指针失效/跨会话",
                detail = "不会自动删除或改接消息；请在对应会话内分支/重建对话处理",
            )
        }

        // 2. Attachment local files existence.
        run {
            var missing = 0
            val samples = ArrayList<String>(5)
            db.openHelper.readableDatabase.query("SELECT fileName, localPath FROM attachments WHERE localPath IS NOT NULL AND localPath != ''", emptyArray<Any?>()).use { c ->
                val nameIdx = c.getColumnIndexOrThrow("fileName")
                val pathIdx = c.getColumnIndexOrThrow("localPath")
                while (c.moveToNext()) {
                    val path = c.getString(pathIdx) ?: continue
                    val f = runCatching { File(path).isFile }.getOrDefault(false)
                    if (!f) {
                        missing++
                        if (samples.size < 5) samples.add(c.getString(nameIdx) ?: path.substringAfterLast('/'))
                    }
                }
            }
            results += DataIntegrityCheckResult(
                key = "attachments", title = "附件本地文件存在性",
                severity = if (missing == 0) AuditSeverities.PASS else AuditSeverities.ISSUE,
                count = missing,
                summary = if (missing == 0) "所有登记本地路径的附件文件均存在" else "有 $missing 条附件记录的本地文件已不存在",
                detail = if (samples.isEmpty()) "" else "缺失示例：" + samples.joinToString("、") { it.take(40) },
            )
        }

        // 3. File pre-write snapshot recoverability (existedBefore=true must carry raw bytes).
        run {
            val nullBlobs = queryCount("SELECT COUNT(*) FROM file_snapshots WHERE existedBefore = 1 AND content IS NULL")
            results += DataIntegrityCheckResult(
                key = "file_snapshots", title = "文件写前快照可恢复性",
                severity = if (nullBlobs == 0) AuditSeverities.PASS else AuditSeverities.ISSUE,
                count = nullBlobs,
                summary = if (nullBlobs == 0) "所有已存在文件的写前快照均保留原始字节" else "有 $nullBlobs 条快照缺少原始字节（回滚时已禁止用空字节覆盖）",
                detail = "可在对应运行记录的文件回滚页查看冲突与恢复副本",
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
        run {
            val runningRuns = queryCount("SELECT COUNT(*) FROM agent_runs WHERE status IN ('RUNNING', 'WAITING')")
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
            db.openHelper.readableDatabase.query("SELECT segmentsJson FROM trial_file_changes", emptyArray<Any?>()).use { c ->
                while (c.moveToNext()) {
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
            db.openHelper.readableDatabase.query("SELECT conditionJson FROM run_expected_artifacts", emptyArray<Any?>()).use { c ->
                while (c.moveToNext()) {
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

        DataIntegrityAuditReport(System.currentTimeMillis(), results, READ_ONLY_NOTE)
    }
}
