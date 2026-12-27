package com.example.dalyoko.harness.trial

import androidx.room.withTransaction
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.BudgetDao
import com.example.dalyoko.data.local.BudgetPoolEntity
import com.example.dalyoko.data.local.DiffLine
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialAdoptionEntity
import com.example.dalyoko.data.local.TrialAdoptionStatuses
import com.example.dalyoko.data.local.TrialAttemptEntity
import com.example.dalyoko.data.local.TrialBaselineEntity
import com.example.dalyoko.data.local.TrialBaselineFileEntity
import com.example.dalyoko.data.local.TrialBranchEntity
import com.example.dalyoko.data.local.TrialChangeTypes
import com.example.dalyoko.data.local.TrialFileChangeEntity
import com.example.dalyoko.data.local.TrialGroupEntity
import com.example.dalyoko.data.local.TrialResultCardEntity
import com.example.dalyoko.data.local.TrialStatuses
import com.example.dalyoko.data.local.decodeToolCalls
import com.example.dalyoko.data.local.diffTextLines
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.TurnPlan
import com.example.dalyoko.harness.WorkspaceFiles
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class BranchExecResult(
    val outcome: String,
    val runId: String? = null,
    val summary: String = "",
    val error: String? = null,
)

data class TrialFileDiff(
    val relativePath: String,
    val existsInA: Boolean,
    val existsInB: Boolean,
    val changeTypeA: String?,
    val changeTypeB: String?,
    val diffAB: List<DiffLine>,
    val segmentsFromB: List<ChangeSegment>,
    val segmentsFromA: List<ChangeSegment>,
)

data class TrialVerificationItem(
    val branchSide: String,
    val label: String,
    val passed: Boolean,
    val detail: String,
    val level: String = if (passed) LEVEL_PASS else LEVEL_FAIL,
) {
    companion object {
        const val LEVEL_PASS = "PASS"
        const val LEVEL_WARN = "WARN"
        const val LEVEL_FAIL = "FAIL"
    }
}

data class TrialSkippedFileInfo(val relativePath: String, val reason: String)

data class TrialSourceInfo(
    val sourceConversationId: String,
    val baseNodeId: String,
    val commonPrefixMessageCount: Int,
    val branchAConversationId: String,
    val branchBConversationId: String,
    val changedPaths: List<String>,
)

data class TrialCompareReport(
    val group: TrialGroupEntity,
    val branchA: TrialBranchEntity,
    val branchB: TrialBranchEntity,
    val answerDiff: List<DiffLine>,
    val fileDiffs: List<TrialFileDiff>,
    val verification: List<TrialVerificationItem>,
    val costMicrosA: Long,
    val costMicrosB: Long,
    val sharedUsedMicros: Long,
    val sourceInfo: TrialSourceInfo,
    val skippedFiles: List<TrialSkippedFileInfo> = emptyList(),
    val baseline: TrialBaselineEntity? = null,
    val attempts: List<TrialAttemptEntity> = emptyList(),
    val lastSuccessA: TrialAttemptEntity? = null,
    val lastSuccessB: TrialAttemptEntity? = null,
)

data class AdoptOutcome(
    val success: Boolean,
    val adoptionId: String? = null,
    val conflict: Boolean = false,
    val message: String,
    val conflictDiff: List<DiffLine> = emptyList(),
)

class TrialManager(
    private val db: AppDatabase,
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val baseWorkspaceProvider: () -> WorkspaceFiles,
    private val runBranchExecutor: suspend (branch: TrialBranchEntity, plan: TurnPlan, trialWs: WorkspaceFiles) -> BranchExecResult,
    private val trialWorkRootProvider: () -> File,
    private val trialResultRootProvider: () -> File,
    private val profileIdProvider: () -> String = { "deepseek" },
    private val modelProvider: () -> String = { "deepseek-flash" },
    private val demoWorkspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.demoWorkspace() },
    private val demoModeProvider: () -> Boolean = { false },
    private val baselineWriteHook: ((String) -> Unit)? = null,
) {
    private val budgetDao: BudgetDao get() = db.budgetDao()
    private val adoptMutex = Mutex()
    private val branchLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private val cardGenerator = TrialResultCardGenerator(db, trialResultRootProvider)
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        val TRIAL_ALLOWED_TOOLS: Set<String> = setOf("files_list", "files_read", "files_write", "files_edit")
        const val MAX_BASELINE_FILES = 200
        const val MAX_BASELINE_TOTAL_BYTES = 32L * 1024 * 1024
        val MAX_BASELINE_FILE_BYTES: Long = WorkspaceFiles.MAX_SNAPSHOT_BYTES
    }

    fun observeGroups() = db.trialGroupDao().observeAll()
    suspend fun getGroup(groupId: String): TrialGroupEntity? = db.trialGroupDao().get(groupId)
    suspend fun getBranches(groupId: String): List<TrialBranchEntity> = db.trialBranchDao().getByGroup(groupId)
    fun observeBranches(groupId: String) = db.trialBranchDao().observeByGroup(groupId)
    fun observeAdoptions(groupId: String) = db.trialAdoptionDao().observeByGroup(groupId)
    fun observeCards(groupId: String) = db.trialResultCardDao().observeByGroup(groupId)
    fun observeBaselines(groupId: String): Flow<TrialBaselineEntity?> = db.trialBaselineDao().observe(groupId)

    private fun baselinesRoot(): File = File(trialResultRootProvider(), "baselines")
    private fun branchFilesRoot(): File = File(trialResultRootProvider(), "branch-files")

    suspend fun createTrialGroup(
        sourceConversationId: String,
        baseNodeId: String,
        title: String,
        sharedBudgetLimitMicros: Long,
        instructionA: String,
        instructionB: String,
        sharedMaxRequests: Int = 40,
    ): Pair<TrialGroupEntity, List<TrialBranchEntity>> = withContext(Dispatchers.IO) {
        require(sharedBudgetLimitMicros > 0L) { "共享总预算必须大于 0" }
        val now = System.currentTimeMillis()
        val gid = UUID.randomUUID().toString()
        val poolKey = "trial:$gid"
        val group = TrialGroupEntity(
            id = gid, sourceConversationId = sourceConversationId, baseNodeId = baseNodeId,
            sharedPoolKey = poolKey, sharedBudgetLimitMicros = sharedBudgetLimitMicros,
            sharedMaxRequests = sharedMaxRequests.coerceIn(1, 200), title = title.ifBlank { "分支试做" }, createdAt = now,
        )
        val branchA = TrialBranchEntity(
            id = UUID.randomUUID().toString(), groupId = gid, side = "A",
            trialConversationId = "trial-${gid.take(8)}-a", instruction = instructionA.ifBlank { title },
            status = TrialStatuses.CREATED, createdAt = now, updatedAt = now,
        )
        val branchB = TrialBranchEntity(
            id = UUID.randomUUID().toString(), groupId = gid, side = "B",
            trialConversationId = "trial-${gid.take(8)}-b", instruction = instructionB.ifBlank { title },
            status = TrialStatuses.CREATED, createdAt = now, updatedAt = now,
        )

        // Freeze baseline ONCE per trial group before any branch executes.
        val isDemo = demoModeProvider()
        val srcWs = if (isDemo) demoWorkspaceProvider() else baseWorkspaceProvider()
        val srcKey = if (isDemo) "demo" else "default"
        freezeBaselineSnapshot(gid, srcWs, srcKey)

        budgetDao.insertPoolIgnore(BudgetPoolEntity(poolKey, group.sharedBudgetLimitMicros, group.sharedMaxRequests, now, now))
        budgetDao.updatePool(poolKey, group.sharedBudgetLimitMicros, group.sharedMaxRequests, now)
        db.withTransaction {
            db.trialGroupDao().upsert(group)
            db.trialBranchDao().upsert(branchA)
            db.trialBranchDao().upsert(branchB)
        }
        group to listOf(branchA, branchB)
    }

    /** Copy at most 200 files and 32 MiB from a workspace; anything skipped is recorded with an explicit reason. */
    private suspend fun freezeBaselineSnapshot(groupId: String, srcWs: WorkspaceFiles, srcKey: String) {
        val rootDir = baselinesRoot().apply { mkdirs() }
        val finalDir = File(rootDir, groupId)
        val tmpDir = File(rootDir, "$groupId.building-${UUID.randomUUID().toString().take(6)}")
        if (finalDir.exists()) throw IllegalStateException("试做基准目录已存在，拒绝覆盖冻结基准：$groupId")
        tmpDir.mkdirs()
        val tmpWs = WorkspaceFiles(tmpDir)
        val rows = ArrayList<TrialBaselineFileEntity>()
        var includedCount = 0
        var totalBytes = 0L
        var cumulativeExceeded = false
        try {
            val (files, dirErrors) = enumerateWorkspace(srcWs)
            for ((dirRel, err) in dirErrors) {
                rows += TrialBaselineFileEntity(
                    id = UUID.randomUUID().toString(), groupId = groupId,
                    relativePath = "$dirRel/（目录遍历失败）", included = false,
                    skipReason = "目录遍历失败，子项不纳入比较也不视为删除：$err",
                )
            }
            files.forEachIndexed { idx, rel ->
                when {
                    includedCount >= MAX_BASELINE_FILES -> {
                        rows += skipRow(groupId, rel, "超出 $MAX_BASELINE_FILES 个基准复制文件上限（第 ${idx + 1} 个）")
                    }
                    cumulativeExceeded -> {
                        rows += skipRow(groupId, rel, "超出 32 MiB 基准累计体积上限")
                    }
                    else -> {
                        val readOutcome = readFileForBaseline(srcWs, rel)
                        val bytes = readOutcome.first
                        if (bytes == null) {
                            rows += skipRow(groupId, rel, readOutcome.second ?: "读取失败")
                        } else if (totalBytes + bytes.size > MAX_BASELINE_TOTAL_BYTES) {
                            cumulativeExceeded = true
                            rows += skipRow(groupId, rel, "超出 32 MiB 基准累计体积上限")
                        } else {
                            val copiedOk = runCatching {
                                baselineWriteHook?.invoke(rel)
                                tmpWs.restoreBytes(rel, bytes)
                                val back = tmpWs.readBytesIfExists(rel, MAX_BASELINE_FILE_BYTES)
                                back != null && back.contentEquals(bytes)
                            }.getOrDefault(false)
                            if (!copiedOk) {
                                tmpWs.deleteFile(rel)
                                rows += skipRow(groupId, rel, "复制到冻结基准失败（复制中断或写入失败），未纳入比较")
                            } else {
                                totalBytes += bytes.size
                                includedCount++
                                rows += TrialBaselineFileEntity(
                                    id = UUID.randomUUID().toString(), groupId = groupId,
                                    relativePath = rel, sha256 = sha256Hex(bytes), sizeBytes = bytes.size.toLong(),
                                    included = true, skipReason = null,
                                )
                            }
                        }
                    }
                }
            }
            val finalCanonical = finalDir.canonicalFile
            if (!tmpDir.renameTo(finalCanonical)) {
                throw java.io.IOException("冻结基准目录落盘重命名失败：$groupId")
            }
            val skippedCount = rows.count { !it.included }
            val summaryJson = skippedSummaryJson(rows.filter { !it.included }.mapNotNull { it.skipReason })
            val baseline = TrialBaselineEntity(
                groupId = groupId, rootPath = finalCanonical.absolutePath,
                versionTag = UUID.randomUUID().toString(), sourceWorkspaceKey = srcKey,
                fileCount = includedCount, skippedCount = skippedCount,
                skippedSummaryJson = summaryJson, frozenAt = System.currentTimeMillis(),
            )
            db.withTransaction {
                db.trialBaselineDao().upsert(baseline)
                db.trialBaselineFileDao().upsertAll(rows)
            }
        } catch (t: Throwable) {
            tmpDir.deleteRecursively()
            finalDir.deleteRecursively()
            throw IllegalStateException("冻结试做基准失败，未创建试做组：${t.message?.take(160)}", t)
        }
    }

    private fun skipRow(groupId: String, rel: String, reason: String) = TrialBaselineFileEntity(
        id = UUID.randomUUID().toString(), groupId = groupId,
        relativePath = rel, sha256 = null, sizeBytes = 0L, included = false, skipReason = reason,
    )

    private fun readFileForBaseline(ws: WorkspaceFiles, rel: String): Pair<ByteArray?, String?> = try {
        val b = ws.readBytesIfExists(rel, MAX_BASELINE_FILE_BYTES)
        if (b == null) Pair(null, "文件不存在或非常规文件/符号链接，未纳入复制") else Pair(b, null)
    } catch (e: Exception) {
        val msg = e.message.orEmpty()
        val reason = if (msg.contains("大小") || msg.contains("上限")) "单文件超过 4 MiB 大小上限，未纳入复制（$msg）" else "文件不可读或读取失败：${msg.take(80)}"
        Pair(null, reason)
    }

    private fun skippedSummaryJson(reasons: List<String>): String {
        val grouped = reasons.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
        return buildJsonArray {
            grouped.forEach { (reason, count) ->
                add(buildJsonObject { put("reason", reason); put("count", count) })
            }
        }.toString()
    }

    private fun parseSkippedSummary(raw: String): List<TrialSkippedFileInfo> = runCatching {
        json.parseToJsonElement(raw).jsonArray.map { el ->
            val obj = el.jsonObject
            val reason = obj["reason"]?.jsonPrimitive?.content.orEmpty()
            val count = obj["count"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            TrialSkippedFileInfo("共 $count 项", reason)
        }
    }.getOrDefault(emptyList())

    /** Enumerate relative files plus directory errors; directory listing failures are never treated as "no files". */
    private fun enumerateWorkspace(ws: WorkspaceFiles): Pair<List<String>, List<Pair<String, String>>> {
        val out = ArrayList<String>()
        val errors = ArrayList<Pair<String, String>>()
        val queue = ArrayDeque<String>()
        queue.add(".")
        var visited = 0
        while (queue.isNotEmpty() && visited < 5000) {
            val dir = queue.removeFirst()
            val listing = try {
                ws.list(dir)
            } catch (e: Exception) {
                errors += dir to (e.message ?: "目录不可读")
                continue
            }
            if (listing.truncated) {
                errors += dir to "目录枚举达到工作区单次列表上限（${listing.entries.size} 项，truncated=true），未列出的子项不视为删除"
            }
            for (entry in listing.entries) {
                visited++
                if (entry.isDirectory) queue.add(entry.relativePath) else out.add(entry.relativePath)
            }
        }
        if (queue.isNotEmpty()) {
            errors += "." to "目录遍历条目超过 5000 项上限，剩余未遍历项不视为删除"
        }
        return out.distinct().sorted() to errors
    }

    private fun workspaceForSourceKey(srcKey: String): WorkspaceFiles =
        if (srcKey == "demo") demoWorkspaceProvider() else baseWorkspaceProvider()

    /** Run one branch in its own exclusive sandbox from the frozen baseline; never writes DELETED or touches uncopied originals. */
    suspend fun executeBranch(groupId: String, branchId: String): TrialBranchEntity {
        val lock = branchLocks.getOrPut(branchId) { Mutex() }
        return lock.withLock { executeBranchInternal(groupId, branchId) }
    }

    private suspend fun executeBranchInternal(groupId: String, branchId: String): TrialBranchEntity = withContext(Dispatchers.IO) {
        val group = db.trialGroupDao().get(groupId) ?: throw IllegalArgumentException("试做组不存在")
        var branch = db.trialBranchDao().get(branchId) ?: throw IllegalArgumentException("试做分支不存在")
        if (branch.groupId != groupId) throw IllegalArgumentException("分支不属于指定试做组，已拒绝跨组执行")

        // Ensure this group has a verified frozen baseline. Legacy groups (created before v9) get one frozen on first re-run only.
        var baseline = db.trialBaselineDao().get(groupId)
        if (baseline == null) {
            val isDemo = branch.trialConversationId.isNotBlank() && demoModeProvider()
            val srcWs = if (isDemo) demoWorkspaceProvider() else baseWorkspaceProvider()
            freezeBaselineSnapshot(groupId, srcWs, if (isDemo) "demo" else "default")
            baseline = db.trialBaselineDao().get(groupId)
        }
        val frozenBaseline = baseline
        if (frozenBaseline == null || !File(frozenBaseline.rootPath).isDirectory) {
            return@withContext failBeforeAttemptWithoutSandbox(
                group, branch, "冻结基准快照目录已丢失（缓存丢失），已停止运行且未回退实时工作区；请重新创建试做组",
            )
        }
        val frozenDir = File(frozenBaseline.rootPath)
        val frozenWs = WorkspaceFiles(frozenDir)
        val baselineFiles = db.trialBaselineFileDao().getByGroup(groupId)
        val includedBaselineFiles = baselineFiles.filter { it.included }

        val attemptId = UUID.randomUUID().toString()
        val trialDir = File(trialWorkRootProvider(), "$groupId/attempt-${attemptId.take(10)}")
        trialDir.mkdirs()
        val trialWs = WorkspaceFiles(trialDir)
        val startedAt = System.currentTimeMillis()

        var attempt = TrialAttemptEntity(
            id = attemptId, branchId = branch.id, groupId = group.id, runId = null,
            status = TrialStatuses.RUNNING, createdAt = startedAt,
        )
        db.trialAttemptDao().upsert(attempt)
        branch = branch.copy(status = TrialStatuses.RUNNING, updatedAt = startedAt, error = null)
        db.trialBranchDao().upsert(branch)

        val runtimeSkipped = LinkedHashMap<String, String>()
        // Populate sandbox strictly from frozen baseline included files; record any sandbox copy failure as skip (never delete).
        for (bf in includedBaselineFiles) {
            val copied = runCatching {
                val bytes = frozenWs.readBytesIfExists(bf.relativePath, MAX_BASELINE_FILE_BYTES)
                    ?: throw java.io.IOException("冻结文件读取为空")
                trialWs.restoreBytes(bf.relativePath, bytes)
                true
            }.getOrDefault(false)
            if (!copied) {
                runtimeSkipped[bf.relativePath] = "冻结基准文件复制到本次沙盒失败，已排除在本次比较之外（不判删除）"
            }
        }

        val sourceAll = db.messageDao().getByConversation(group.sourceConversationId)
        val commonPrefix = runCatching { reconstructPath(sourceAll, group.baseNodeId) }.getOrDefault(emptyList())
        val model = modelProvider()
        val profileId = profileIdProvider()

        var execResult: BranchExecResult? = null
        var cancelled = false
        var timedOut = false
        var fatalPreparationError: String? = null
        var plan: TurnPlan? = null
        try {
            if (commonPrefix.isEmpty() && group.baseNodeId.isNotBlank()) {
                throw IllegalArgumentException("基准节点不存在，无法继承共同资料")
            }
            val existingConv = db.conversationDao().get(branch.trialConversationId)
            val isNewConv = existingConv == null
            val expectedLeaf = existingConv?.currentLeafId
            val parentForUser = if (isNewConv) group.baseNodeId.ifBlank { null } else expectedLeaf
            val userMsg = MessageEntity(
                id = UUID.randomUUID().toString(), conversationId = branch.trialConversationId,
                parentId = parentForUser, role = MessageRoles.USER, content = branch.instruction,
                provider = profileId, model = model, createdAt = System.currentTimeMillis(), status = "COMPLETED",
            )
            plan = TurnPlan(
                conversationId = branch.trialConversationId,
                expectedLeaf = expectedLeaf, isNew = isNewConv, preferredModel = model, thinking = "off", taskMode = true,
                path = commonPrefix + listOf(userMsg), files = emptyList(), insertUser = true,
                permissionMode = AgentPermissionMode.AUTO_EDIT, providerProfileId = profileId,
                toolWhitelist = TRIAL_ALLOWED_TOOLS, budgetPoolKey = group.sharedPoolKey,
                customWorkspaceRoot = trialDir.absolutePath,
            )
            try {
                execResult = runBranchExecutor(branch, plan!!, trialWs)
            } catch (be: com.example.dalyoko.data.budget.BudgetExceededException) {
                execResult = BranchExecResult(TrialStatuses.BUDGET_STOPPED, error = be.message ?: "预算已用完，试做分支停止")
            } catch (t: TimeoutCancellationException) {
                timedOut = true
            } catch (c: CancellationException) {
                cancelled = true
            } catch (e: Exception) {
                execResult = BranchExecResult(TrialStatuses.FAILED, summary = "", error = e.message ?: "试做运行异常")
            }
        } catch (e: Exception) {
            fatalPreparationError = e.message ?: "试做运行前准备失败"
        }

        // Finalization in NonCancellable so cancellation never leaves RUNNING rows or temp sandboxes behind.
        val updated = withContext(NonCancellable) {
            finalizeAttempt(
                group = group,
                originalBranch = branch,
                attempt = attempt,
                trialWs = trialWs,
                trialDir = trialDir,
                frozenWs = frozenWs,
                includedBaselineFiles = includedBaselineFiles,
                sandboxExcludedPaths = runtimeSkipped.keys.toSet(),
                runtimeSkipped = runtimeSkipped,
                execResult = execResult,
                cancelled = cancelled,
                timedOut = timedOut,
                preparationError = fatalPreparationError,
            )
        }
        updated
    }

    private suspend fun failBeforeAttemptWithoutSandbox(
        group: TrialGroupEntity,
        branch: TrialBranchEntity,
        message: String,
    ): TrialBranchEntity {
        val now = System.currentTimeMillis()
        val attemptId = UUID.randomUUID().toString()
        db.trialAttemptDao().upsert(
            TrialAttemptEntity(
                id = attemptId, branchId = branch.id, groupId = group.id, status = TrialStatuses.FAILED,
                error = message, createdAt = now, finishedAt = now,
            ),
        )
        val updated = branch.copy(status = TrialStatuses.FAILED, error = message, resultSummary = "", updatedAt = now)
        db.trialBranchDao().upsert(updated)
        return updated
    }

    private suspend fun finalizeAttempt(
        group: TrialGroupEntity,
        originalBranch: TrialBranchEntity,
        attempt: TrialAttemptEntity,
        trialWs: WorkspaceFiles,
        trialDir: File,
        frozenWs: WorkspaceFiles,
        includedBaselineFiles: List<TrialBaselineFileEntity>,
        sandboxExcludedPaths: Set<String>,
        runtimeSkipped: LinkedHashMap<String, String>,
        execResult: BranchExecResult?,
        cancelled: Boolean,
        timedOut: Boolean,
        preparationError: String?,
    ): TrialBranchEntity {
        val now = System.currentTimeMillis()
        var deltaError: String? = null
        val newChanges = ArrayList<TrialFileChangeEntity>()
        val persistedRows = ArrayList<Pair<String, ByteArray>>()

        try {
            val includedSet = includedBaselineFiles.map { it.relativePath }.toSet()
            val compareIncluded = includedBaselineFiles
                .map { it.relativePath }
                .filter { it !in sandboxExcludedPaths }
            for (rel in compareIncluded) {
                val baseBytes = runCatching { frozenWs.readBytesIfExists(rel, MAX_BASELINE_FILE_BYTES) }.getOrNull()
                if (baseBytes == null) {
                    runtimeSkipped[rel] = "冻结基准文件读取失败，已跳过比较（不判删除）"
                    continue
                }
                val trialBytes = runCatching { trialWs.readBytesIfExists(rel, MAX_BASELINE_FILE_BYTES) }.getOrNull()
                if (trialBytes == null) {
                    runtimeSkipped[rel] = "沙盒内文件缺失或不可读，按跳过处理（不判删除）"
                    continue
                }
                if (!baseBytes.contentEquals(trialBytes)) {
                    val segs = TrialSegmentCodec.computeSegments(String(baseBytes, Charsets.UTF_8), String(trialBytes, Charsets.UTF_8))
                    newChanges += TrialFileChangeEntity(
                        id = UUID.randomUUID().toString(), branchId = originalBranch.id, relativePath = rel,
                        changeType = TrialChangeTypes.MODIFIED, baseHash = sha256Hex(baseBytes),
                        segmentsJson = TrialSegmentCodec.encode(segs), updatedAt = now,
                    )
                    persistedRows += rel to trialBytes
                }
            }
            // Files newly created inside this exclusive sandbox that are not part of the included baseline set
            val (sandboxFiles, sandboxDirErrors) = enumerateWorkspace(trialWs)
            for ((dirRel, err) in sandboxDirErrors) {
                runtimeSkipped["$dirRel/（目录遍历失败）"] = "沙盒目录遍历失败：$err（其中文件不视为删除）"
            }
            for (rel in sandboxFiles) {
                if (rel in includedSet) continue
                val trialBytes = runCatching { trialWs.readBytesIfExists(rel, MAX_BASELINE_FILE_BYTES) }.getOrNull()
                if (trialBytes == null) {
                    runtimeSkipped[rel] = "沙盒新增文件读取失败，未纳入差异记录"
                    continue
                }
                val segs = TrialSegmentCodec.computeSegments("", String(trialBytes, Charsets.UTF_8))
                newChanges += TrialFileChangeEntity(
                    id = UUID.randomUUID().toString(), branchId = originalBranch.id, relativePath = rel,
                    changeType = TrialChangeTypes.CREATED, baseHash = null,
                    segmentsJson = TrialSegmentCodec.encode(segs), updatedAt = now,
                )
                persistedRows += rel to trialBytes
            }

            // Atomic replacement of branch deltas: either all new deltas persist or old persisted deltas roll back intact.
            db.withTransaction {
                val oldRows = db.trialFileChangeDao().getByBranch(originalBranch.id)
                for (old in oldRows) db.trialFileChangeDao().deleteForPath(originalBranch.id, old.relativePath)
                for (row in newChanges) db.trialFileChangeDao().upsert(row)
            }
        } catch (e: Exception) {
            deltaError = "增量落库失败：${e.message?.take(200)}"
        }

        // Persist verifiable branch file snapshots BEFORE deleting the temporary sandbox directory.
        if (deltaError == null) {
            try {
                persistBranchSnapshotFiles(originalBranch.id, persistedRows)
            } catch (e: Exception) {
                deltaError = "分支文件持久副本写入失败：${e.message?.take(200)}"
            }
        }

        val thisRunId = execResult?.runId
        val thisRunMessage = thisRunId?.let { rid ->
            runCatching {
                db.messageDao().getByConversation(originalBranch.trialConversationId).lastOrNull {
                    it.runId == rid && it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" &&
                        decodeToolCalls(it.toolCallsJson).isEmpty() && it.content.isNotBlank()
                }
            }.getOrNull()
        }
        val rawSummary = execResult?.summary.orEmpty().ifBlank { thisRunMessage?.content.orEmpty() }
        val ledgerEntries = thisRunId?.let { rid -> runCatching { budgetDao.getByRun(rid) }.getOrDefault(emptyList()) }.orEmpty()
        val incrementalCost = ledgerEntries.sumOf { e -> e.settledCostMicros ?: e.reservedCostMicros }

        val status: String
        var finalSummary = rawSummary
        val errors = ArrayList<String>()
        execResult?.error?.takeIf { it.isNotBlank() }?.let { errors += it }
        if (preparationError != null) errors += preparationError
        if (deltaError != null) errors += deltaError

        when {
            deltaError != null -> {
                status = if (cancelled || timedOut) TrialStatuses.RESULT_REVIEW else TrialStatuses.FAILED
            }
            cancelled -> {
                status = TrialStatuses.STOPPED
                if (errors.isEmpty()) errors += "已取消并保留可确认的部分结果"
            }
            timedOut -> {
                status = TrialStatuses.RESULT_REVIEW
                errors += "试做运行超时已停止，结果待核对"
            }
            preparationError != null -> {
                status = TrialStatuses.FAILED
            }
            else -> {
                status = execResult?.outcome ?: TrialStatuses.FAILED
                if (status == TrialStatuses.FAILED && errors.isEmpty()) errors += "试做运行失败"
            }
        }
        // Never present previous-attempt text as this attempt's answer when this attempt failed without producing output.
        if (status == TrialStatuses.FAILED && rawSummary.isBlank()) finalSummary = ""
        if (status == TrialStatuses.FAILED && preparationError != null) finalSummary = rawSummary
        val finalError = errors.joinToString("；").takeIf { it.isNotBlank() }

        val updatedAttempt = attempt.copy(
            runId = thisRunId, status = status, resultSummary = finalSummary, error = finalError,
            costMicros = incrementalCost, deltaApplied = deltaError == null && preparationError == null,
            deltaError = deltaError, skippedJson = skippedJsonList(runtimeSkipped),
            finishedAt = now,
        )
        val updatedBranch = originalBranch.copy(
            status = status, runId = thisRunId, resultSummary = finalSummary,
            resultMessageId = thisRunMessage?.id, costMicros = incrementalCost, error = finalError, updatedAt = now,
        )
        withContext(NonCancellable) {
            db.withTransaction {
                db.trialAttemptDao().upsert(updatedAttempt)
                db.trialBranchDao().upsert(updatedBranch)
            }
            // Clean exclusive sandbox last, after deltas and attempt rows are durably committed.
            repeat(2) {
                runCatching { trialDir.deleteRecursively() }
            }
        }
        return updatedBranch
    }

    private fun skippedJsonList(map: Map<String, String>): String = buildJsonArray {
        map.entries.forEach { (path, reason) ->
            add(buildJsonObject { put("path", path); put("reason", reason) })
        }
    }.toString()

    private fun parseSkippedList(raw: String): List<TrialSkippedFileInfo> = runCatching {
        json.parseToJsonElement(raw).jsonArray.map { el ->
            val obj = el.jsonObject
            TrialSkippedFileInfo(
                obj["path"]?.jsonPrimitive?.content.orEmpty(),
                obj["reason"]?.jsonPrimitive?.content.orEmpty(),
            )
        }
    }.getOrDefault(emptyList())

    private fun branchSnapshotDir(branchId: String): File = File(branchFilesRoot(), branchId)

    private fun persistBranchSnapshotFiles(branchId: String, files: List<Pair<String, ByteArray>>) {
        val root = branchFilesRoot().apply { mkdirs() }
        val tmp = File(root, "$branchId.tmp-${UUID.randomUUID().toString().take(6)}").apply { mkdirs() }
        val final = branchSnapshotDir(branchId)
        try {
            for ((rel, bytes) in files) {
                val f = File(tmp, rel).canonicalFile
                if (!f.path.startsWith(tmp.canonicalPath + File.separator)) throw java.io.IOException("持久副本路径越界：$rel")
                f.parentFile?.mkdirs()
                f.writeBytes(bytes)
            }
            if (final.exists()) final.deleteRecursively()
            if (!tmp.renameTo(final)) {
                final.mkdirs()
                for (f in tmp.listFiles().orEmpty()) f.copyRecursively(File(final, f.name), overwrite = true)
                tmp.deleteRecursively()
            }
        } catch (t: Throwable) {
            tmp.deleteRecursively()
            throw t
        }
    }

    private fun frozenWorkspaceForGroupOrNull(baseline: TrialBaselineEntity?): WorkspaceFiles? {
        if (baseline == null || !File(baseline.rootPath).isDirectory) return null
        return runCatching { WorkspaceFiles(File(baseline.rootPath)) }.getOrNull()
    }

    suspend fun resolveBranchFileContent(branchId: String, relativePath: String): ByteArray? {
        val branch = db.trialBranchDao().get(branchId) ?: return null
        val baseline = db.trialBaselineDao().get(branch.groupId)
        val frozenWs = frozenWorkspaceForGroupOrNull(baseline)
        val change = db.trialFileChangeDao().getForPath(branchId, relativePath)
        if (change == null) {
            if (frozenWs != null && baseline != null) {
                val bf = db.trialBaselineFileDao().getForPath(branch.groupId, relativePath)
                if (bf != null && bf.included) {
                    return runCatching { frozenWs.readBytesIfExists(relativePath, MAX_BASELINE_FILE_BYTES) }.getOrNull()
                }
                return null
            }
            return runCatching { workspaceForSourceKey("default").readBytesIfExists(relativePath) }.getOrNull()
        }
        if (change.changeType == TrialChangeTypes.DELETED) return null
        val segs = TrialSegmentCodec.decode(change.segmentsJson)
        if (change.changeType == TrialChangeTypes.CREATED || change.baseHash == null) {
            return TrialSegmentCodec.applyAllSegments("", segs).toByteArray(Charsets.UTF_8)
        }
        val frozenBytes = frozenWs?.let { w -> runCatching { w.readBytesIfExists(relativePath, MAX_BASELINE_FILE_BYTES) }.getOrNull() }
        if (frozenBytes != null && change.baseHash == sha256Hex(frozenBytes)) {
            return TrialSegmentCodec.applyAllSegments(String(frozenBytes, Charsets.UTF_8), segs).toByteArray(Charsets.UTF_8)
        }
        val baseWs = workspaceForSourceKey(baseline?.sourceWorkspaceKey ?: "default")
        val liveBytes = runCatching { baseWs.readBytesIfExists(relativePath, MAX_BASELINE_FILE_BYTES) }.getOrNull()
        if (liveBytes != null && sha256Hex(liveBytes) == change.baseHash) {
            return TrialSegmentCodec.applyAllSegments(String(liveBytes, Charsets.UTF_8), segs).toByteArray(Charsets.UTF_8)
        }
        val persistedFile = File(branchSnapshotDir(branchId), relativePath)
        val persistedBytes = runCatching { if (persistedFile.isFile) persistedFile.readBytes() else null }.getOrNull()
        if (persistedBytes != null) return persistedBytes
        return null
    }

    suspend fun computeBranchCostMicros(branch: TrialBranchEntity): Long {
        val runId = branch.runId ?: return branch.costMicros
        val entries = runCatching { budgetDao.getByRun(runId) }.getOrDefault(emptyList())
        return if (entries.isEmpty()) branch.costMicros else entries.sumOf { it.settledCostMicros ?: it.reservedCostMicros }
    }

    suspend fun buildCompareReport(groupId: String): TrialCompareReport {
        val group = db.trialGroupDao().get(groupId) ?: throw IllegalArgumentException("试做组不存在")
        val branches = db.trialBranchDao().getByGroup(groupId)
        val branchA = branches.first { it.side == "A" }
        val branchB = branches.first { it.side == "B" }

        val answerDiff = diffTextLines(branchA.resultSummary, branchB.resultSummary)
        val changesA = db.trialFileChangeDao().getByBranch(branchA.id).associateBy { it.relativePath }
        val changesB = db.trialFileChangeDao().getByBranch(branchB.id).associateBy { it.relativePath }
        val allPaths = (changesA.keys + changesB.keys).toSet().sorted()

        val fileDiffs = ArrayList<TrialFileDiff>()
        for (path in allPaths) {
            val bytesA = if (changesA[path]?.changeType == TrialChangeTypes.DELETED) null else resolveBranchFileContent(branchA.id, path)
            val bytesB = if (changesB[path]?.changeType == TrialChangeTypes.DELETED) null else resolveBranchFileContent(branchB.id, path)
            val textA = bytesA?.toString(Charsets.UTF_8).orEmpty()
            val textB = bytesB?.toString(Charsets.UTF_8).orEmpty()
            fileDiffs += TrialFileDiff(
                relativePath = path,
                existsInA = bytesA != null,
                existsInB = bytesB != null,
                changeTypeA = changesA[path]?.changeType ?: "UNCHANGED",
                changeTypeB = changesB[path]?.changeType ?: "UNCHANGED",
                diffAB = diffTextLines(textA, textB),
                segmentsFromB = changesB[path]?.let { TrialSegmentCodec.decode(it.segmentsJson) }.orEmpty(),
                segmentsFromA = changesA[path]?.let { TrialSegmentCodec.decode(it.segmentsJson) }.orEmpty(),
            )
        }

        val verification = mutableListOf<TrialVerificationItem>()
        for (sideBranch in listOf("A" to branchA, "B" to branchB)) {
            val (side, br) = sideBranch
            when (br.status) {
                TrialStatuses.COMPLETED -> verification += TrialVerificationItem(
                    side, "分支状态", true, "当前状态：COMPLETED（本轮完整完成）", TrialVerificationItem.LEVEL_PASS,
                )
                TrialStatuses.BUDGET_STOPPED -> verification += TrialVerificationItem(
                    side, "预算停止（不标记通过）", false, "当前状态：BUDGET_STOPPED，已保留已有成果，但未完成完整验证", TrialVerificationItem.LEVEL_WARN,
                )
                TrialStatuses.CREATED -> verification += TrialVerificationItem(
                    side, "未运行跳过验证", false, "当前状态：CREATED，尚未运行试做", TrialVerificationItem.LEVEL_WARN,
                )
                TrialStatuses.RESULT_REVIEW -> verification += TrialVerificationItem(
                    side, "结果待核对（跳过通过）", false, "当前状态：RESULT_REVIEW，结果不确定需人工核对：${br.error.orEmpty()}", TrialVerificationItem.LEVEL_WARN,
                )
                TrialStatuses.STOPPED -> verification += TrialVerificationItem(
                    side, "已中断未完整验证", false, "当前状态：STOPPED：${br.error.orEmpty()}", TrialVerificationItem.LEVEL_WARN,
                )
                else -> verification += TrialVerificationItem(
                    side, "分支失败", false, "当前状态：${br.status}（${br.error.orEmpty()}）", TrialVerificationItem.LEVEL_FAIL,
                )
            }
            val brChanges = db.trialFileChangeDao().getByBranch(br.id)
            if (brChanges.isEmpty()) {
                verification += TrialVerificationItem(
                    side, "文件产物验证（跳过）", false, "无已验证文件增量（跳过文件格式验证，不显示通过）", TrialVerificationItem.LEVEL_WARN,
                )
            }
            for (chg in brChanges) {
                if (chg.changeType == TrialChangeTypes.DELETED) {
                    verification += TrialVerificationItem(
                        side, chg.relativePath, false, "历史删除记录仅展示，不执行也不通过验证", TrialVerificationItem.LEVEL_WARN,
                    )
                    continue
                }
                val bytes = resolveBranchFileContent(br.id, chg.relativePath)
                if (bytes == null) {
                    verification += TrialVerificationItem(
                        side, chg.relativePath, false, "分支持久内容不可用，格式检查未通过", TrialVerificationItem.LEVEL_FAIL,
                    )
                } else {
                    val (ok, detail) = TrialFormatChecks.verifyNonPdf(chg.relativePath, bytes)
                    verification += TrialVerificationItem(
                        side, chg.relativePath, ok, detail,
                        if (ok) TrialVerificationItem.LEVEL_PASS else TrialVerificationItem.LEVEL_FAIL,
                    )
                }
            }
        }

        val baseline = db.trialBaselineDao().get(groupId)
        val skippedList = ArrayList<TrialSkippedFileInfo>()
        if (baseline != null) {
            val bFiles = db.trialBaselineFileDao().getByGroup(groupId)
            for (bf in bFiles.filter { !it.included }) {
                skippedList += TrialSkippedFileInfo(bf.relativePath, bf.skipReason ?: "未纳入基准复制")
            }
            if (skippedList.isEmpty() && baseline.skippedCount > 0) {
                skippedList += parseSkippedSummary(baseline.skippedSummaryJson)
            }
            val attempts = db.trialAttemptDao().getByGroup(groupId)
            val latestA = attempts.firstOrNull { it.branchId == branchA.id }
            val latestB = attempts.firstOrNull { it.branchId == branchB.id }
            for (latest in listOf(latestA, latestB).filterNotNull()) {
                for (item in parseSkippedList(latest.skippedJson)) {
                    skippedList += TrialSkippedFileInfo(item.relativePath, "最近执行跳过：${item.reason}")
                }
            }
            if (skippedList.isNotEmpty()) {
                verification += TrialVerificationItem(
                    "跳过项", "跳过验证汇总（${skippedList.size} 项未纳入比较）", false,
                    "共 ${skippedList.size} 个文件/目录未复制或未参与比较，未视为删除，也未通过格式验证", TrialVerificationItem.LEVEL_WARN,
                )
            }
        }

        val costA = computeBranchCostMicros(branchA)
        val costB = computeBranchCostMicros(branchB)
        val poolEntries = runCatching { budgetDao.getByPool(group.sharedPoolKey) }.getOrDefault(emptyList())
        val sharedUsed = poolEntries.sumOf { it.settledCostMicros ?: it.reservedCostMicros }

        val srcAll = db.messageDao().getByConversation(group.sourceConversationId)
        val commonPrefixCount = reconstructPath(srcAll, group.baseNodeId).size
        val attempts = db.trialAttemptDao().getByGroup(groupId)
        val lastSuccessA = attempts.firstOrNull { it.branchId == branchA.id && it.status == TrialStatuses.COMPLETED }
        val lastSuccessB = attempts.firstOrNull { it.branchId == branchB.id && it.status == TrialStatuses.COMPLETED }

        return TrialCompareReport(
            group = group, branchA = branchA.copy(costMicros = costA), branchB = branchB.copy(costMicros = costB),
            answerDiff = answerDiff, fileDiffs = fileDiffs, verification = verification,
            costMicrosA = costA, costMicrosB = costB, sharedUsedMicros = sharedUsed,
            sourceInfo = TrialSourceInfo(
                sourceConversationId = group.sourceConversationId, baseNodeId = group.baseNodeId,
                commonPrefixMessageCount = commonPrefixCount, branchAConversationId = branchA.trialConversationId,
                branchBConversationId = branchB.trialConversationId, changedPaths = allPaths,
            ),
            skippedFiles = skippedList, baseline = baseline, attempts = attempts,
            lastSuccessA = lastSuccessA, lastSuccessB = lastSuccessB,
        )
    }

    suspend fun generateResultCard(branchId: String, format: String, customMarkdown: String? = null): TrialResultCardEntity {
        val branch = db.trialBranchDao().get(branchId) ?: throw IllegalArgumentException("分支不存在")
        return cardGenerator.generateCard(branch, format, customMarkdown = customMarkdown)
    }

    suspend fun adopt(
        sourceBranchId: String,
        targetBranchId: String?,
        relativePath: String,
        segmentIndices: List<Int>? = null,
        confirmConflict: Boolean = false,
    ): AdoptOutcome = adoptMutex.withLock {
        withContext(Dispatchers.IO) {
            val sourceBranch = db.trialBranchDao().get(sourceBranchId)
                ?: return@withContext AdoptOutcome(false, message = "来源分支不存在")

            // Execution-layer hard ban on deletion: legacy DELETED rows can never delete originals or branch files.
            if (db.trialFileChangeDao().getForPath(sourceBranchId, relativePath)?.changeType == TrialChangeTypes.DELETED) {
                return@withContext AdoptOutcome(
                    false,
                    message = "安全策略禁止删除文件：该 DELETED 记录（含历史旧记录）不会执行任何删除，目标原件保持不变",
                )
            }
            val sourceChange = db.trialFileChangeDao().getForPath(sourceBranchId, relativePath)
                ?: return@withContext AdoptOutcome(false, message = "来源分支该文件没有相对基准的变化")

            if (sourceBranch.status == TrialStatuses.RUNNING) {
                return@withContext AdoptOutcome(false, message = "来源分支正在运行中，请等待执行结束后再采用，避免合入不确定内容")
            }

            val targetBranch: TrialBranchEntity? = if (targetBranchId == null) null else {
                val tb = db.trialBranchDao().get(targetBranchId) ?: return@withContext AdoptOutcome(false, message = "目标分支不存在")
                if (tb.groupId != sourceBranch.groupId) {
                    return@withContext AdoptOutcome(false, message = "目标分支不属于同一试做组，已拒绝跨组误合入")
                }
                tb
            }
            val targetLabel = targetBranch?.let { "试做分支 ${it.side}" } ?: "真实工作区"

            // Legacy groups without a verified frozen baseline: view/export allowed, write-back requires re-trial.
            val baseline = db.trialBaselineDao().get(sourceBranch.groupId)
            if (baseline == null || !File(baseline.rootPath).isDirectory) {
                return@withContext AdoptOutcome(
                    false,
                    message = "该试做组没有可靠冻结基准（旧版本试做或基准快照已丢失），可查看与导出结果卡；写回前请重新创建并运行试做",
                )
            }

            val baseWs = workspaceForSourceKey(baseline.sourceWorkspaceKey)
            val currentBaseBytes = runCatching { baseWs.readBytesIfExists(relativePath) }.getOrNull()
            val currentBaseHash = currentBaseBytes?.let { sha256Hex(it) }
            val baseChanged = currentBaseHash != sourceChange.baseHash

            val targetBytesBefore = readTargetBytes(targetBranchId, relativePath, baseWs)
            val targetTextBefore = targetBytesBefore?.toString(Charsets.UTF_8).orEmpty()

            val sourceTextFull = resolveBranchFileContent(sourceBranchId, relativePath)?.toString(Charsets.UTF_8).orEmpty()
            val previewText = when {
                segmentIndices == null -> sourceTextFull
                else -> TrialSegmentCodec.applySegmentsToTarget(targetTextBefore, pickSegments(sourceChange, segmentIndices)).let { r ->
                    if (r.ok) r.text else targetTextBefore + "\n…（冲突段预览）…\n" + pickSegments(sourceChange, segmentIndices).joinToString("\n") { it.newText }
                }
            }
            val diffPreview = diffTextLines(targetTextBefore, previewText)

            if (baseChanged && !confirmConflict) {
                return@withContext AdoptOutcome(
                    success = false, conflict = true,
                    message = "采用前重验基准版本失败：基准文件已发生变化（哈希不一致），已阻止静默覆盖（默认保留原件）。请查看冲突预览确认后再决定是否合入。",
                    conflictDiff = diffPreview,
                )
            }

            val now = System.currentTimeMillis()
            val adoptionId = UUID.randomUUID().toString()
            var preHunksJson = "[]"
            var preBytes: ByteArray? = null
            val preHash = targetBytesBefore?.let { sha256Hex(it) }
            var postHash: String? = null
            var finalMessage = ""

            if (targetBranch != null) {
                val existingTarget = db.trialFileChangeDao().getForPath(targetBranch.id, relativePath)
                preHunksJson = existingTarget?.segmentsJson ?: "NONE"
                val afterBytes: ByteArray
                if (segmentIndices == null && !baseChanged) {
                    val copyEntity = (existingTarget ?: TrialFileChangeEntity(adoptionId, targetBranch.id, relativePath, sourceChange.changeType, sourceChange.baseHash, sourceChange.segmentsJson, now))
                        .copy(segmentsJson = sourceChange.segmentsJson, changeType = sourceChange.changeType, baseHash = sourceChange.baseHash, updatedAt = now)
                    db.trialFileChangeDao().upsert(copyEntity)
                    afterBytes = resolveBranchFileContent(targetBranch.id, relativePath) ?: sourceTextFull.toByteArray(Charsets.UTF_8)
                } else {
                    val srcSegs = pickSegments(sourceChange, segmentIndices)
                    val applied = TrialSegmentCodec.applySegmentsToTarget(targetTextBefore, srcSegs, lenientAppend = confirmConflict)
                    if (!applied.ok) {
                        return@withContext AdoptOutcome(false, conflict = true, message = applied.reason ?: "按段合入冲突，未修改目标", conflictDiff = diffPreview)
                    }
                    val baseTextNow = currentBaseBytes?.toString(Charsets.UTF_8).orEmpty()
                    val newSegs = TrialSegmentCodec.computeSegments(baseTextNow, applied.text)
                    val newType = if (currentBaseHash == null) TrialChangeTypes.CREATED else TrialChangeTypes.MODIFIED
                    db.trialFileChangeDao().upsert(TrialFileChangeEntity(existingTarget?.id ?: adoptionId, targetBranch.id, relativePath, newType, currentBaseHash, TrialSegmentCodec.encode(newSegs), now))
                    afterBytes = applied.text.toByteArray(Charsets.UTF_8)
                    if (applied.reason != null) finalMessage = applied.reason + "；"
                }
                persistSingleBranchSnapshotFile(targetBranch.id, relativePath, afterBytes)
                postHash = sha256Hex(afterBytes)
            } else {
                preBytes = targetBytesBefore
                when {
                    segmentIndices == null -> {
                        baseWs.restoreBytes(relativePath, sourceTextFull.toByteArray(Charsets.UTF_8))
                        postHash = sha256Hex(sourceTextFull.toByteArray(Charsets.UTF_8))
                    }
                    else -> {
                        val applied = TrialSegmentCodec.applySegmentsToTarget(targetTextBefore, pickSegments(sourceChange, segmentIndices), lenientAppend = confirmConflict)
                        if (!applied.ok) return@withContext AdoptOutcome(false, conflict = true, message = applied.reason ?: "合入冲突", conflictDiff = diffPreview)
                        baseWs.restoreBytes(relativePath, applied.text.toByteArray(Charsets.UTF_8))
                        postHash = sha256Hex(applied.text.toByteArray(Charsets.UTF_8))
                        if (applied.reason != null) finalMessage = applied.reason + "；"
                    }
                }
            }

            val entity = TrialAdoptionEntity(
                id = adoptionId, groupId = sourceBranch.groupId, sourceBranchId = sourceBranchId,
                targetBranchId = targetBranch?.id, targetLabel = targetLabel, relativePath = relativePath,
                baseHashAtAdopt = currentBaseHash, preHash = preHash, postHash = postHash,
                preHunksJson = preHunksJson, preBytes = preBytes,
                appliedIndicesJson = segmentIndices?.joinToString(",") ?: "ALL",
                status = TrialAdoptionStatuses.ACTIVE, createdAt = now,
            )
            db.trialAdoptionDao().upsert(entity)
            val modeText = if (segmentIndices == null) "整文件采用" else "按段采用（${segmentIndices.size} 段）"
            AdoptOutcome(true, adoptionId = adoptionId, message = finalMessage + "已完成$modeText → $targetLabel；可随时撤销恢复")
        }
    }

    private fun persistSingleBranchSnapshotFile(branchId: String, relativePath: String, bytes: ByteArray) {
        val dir = branchSnapshotDir(branchId).apply { mkdirs() }
        val f = File(dir, relativePath).canonicalFile
        if (!f.path.startsWith(dir.canonicalPath + File.separator)) throw IllegalArgumentException("分支持久副本路径越界")
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
    }

    private fun pickSegments(change: TrialFileChangeEntity, indices: List<Int>?): List<ChangeSegment> {
        val all = TrialSegmentCodec.decode(change.segmentsJson)
        return if (indices == null) all else indices.filter { it in all.indices }.map { all[it] }
    }

    private suspend fun readTargetBytes(targetBranchId: String?, relativePath: String, baseWs: WorkspaceFiles): ByteArray? =
        if (targetBranchId != null) resolveBranchFileContent(targetBranchId, relativePath)
        else runCatching { baseWs.readBytesIfExists(relativePath) }.getOrNull()

    suspend fun undoAdoption(adoptionId: String): AdoptOutcome = adoptMutex.withLock {
        withContext(Dispatchers.IO) {
            val entity = db.trialAdoptionDao().get(adoptionId) ?: return@withContext AdoptOutcome(false, message = "采用记录不存在")
            if (entity.status == TrialAdoptionStatuses.UNDONE) return@withContext AdoptOutcome(true, message = "该采用已撤销（幂等，无重复副作用）")

            if (entity.targetBranchId == null) {
                val baseline = db.trialBaselineDao().get(entity.groupId)
                val ws = workspaceForSourceKey(baseline?.sourceWorkspaceKey ?: "default")
                val curBytes = runCatching { ws.readBytesIfExists(entity.relativePath) }.getOrNull()
                val curHash = curBytes?.let { sha256Hex(it) }
                if (curHash != entity.postHash) {
                    return@withContext AdoptOutcome(false, conflict = true, message = "目标工作区文件在采用后又被改动（哈希不一致），为避免丢失新修改未自动覆盖")
                }
                val preBytes = entity.preBytes
                if (preBytes != null) ws.restoreBytes(entity.relativePath, preBytes) else ws.deleteFile(entity.relativePath)
                val verifyBytes = runCatching { ws.readBytesIfExists(entity.relativePath) }.getOrNull()
                val ok = if (preBytes == null) verifyBytes == null else verifyBytes != null && verifyBytes.contentEquals(preBytes)
                if (!ok) return@withContext AdoptOutcome(false, message = "撤销后字节校验未通过")
            } else {
                val currentResolved = resolveBranchFileContent(entity.targetBranchId, entity.relativePath)
                val curHash = currentResolved?.let { sha256Hex(it) }
                if (entity.postHash != null && curHash != entity.postHash) {
                    return@withContext AdoptOutcome(false, conflict = true, message = "目标分支文件在采用后又被修改，未自动覆盖")
                }
                val existing = db.trialFileChangeDao().getForPath(entity.targetBranchId, entity.relativePath)
                val now = System.currentTimeMillis()
                if (entity.preHunksJson == "NONE") {
                    db.trialFileChangeDao().deleteForPath(entity.targetBranchId, entity.relativePath)
                    runCatching { File(branchSnapshotDir(entity.targetBranchId), entity.relativePath).delete() }
                } else {
                    val type = existing?.changeType ?: TrialChangeTypes.MODIFIED
                    // Prefer frozen baseline hash when restoring pre-hunks
                    val branch = db.trialBranchDao().get(entity.targetBranchId)
                    val baseline = branch?.let { db.trialBaselineDao().get(it.groupId) }
                    val frozenWs = frozenWorkspaceForGroupOrNull(baseline)
                    val frozenBytes = frozenWs?.let { w -> runCatching { w.readBytesIfExists(entity.relativePath) }.getOrNull() }
                    val restoredBaseHash = if (frozenBytes != null) sha256Hex(frozenBytes) else existing?.baseHash
                    db.trialFileChangeDao().upsert(TrialFileChangeEntity(existing?.id ?: UUID.randomUUID().toString(), entity.targetBranchId, entity.relativePath, type, restoredBaseHash, entity.preHunksJson, now))
                }
                val afterUndo = resolveBranchFileContent(entity.targetBranchId, entity.relativePath)
                if (afterUndo != null) persistSingleBranchSnapshotFile(entity.targetBranchId, entity.relativePath, afterUndo)
                val ok = if (entity.preHash != null) afterUndo != null && sha256Hex(afterUndo) == entity.preHash else afterUndo == null
                if (!ok) return@withContext AdoptOutcome(false, message = "分支撤销恢复后哈希校验未通过")
            }
            db.trialAdoptionDao().upsert(entity.copy(status = TrialAdoptionStatuses.UNDONE, undoneAt = System.currentTimeMillis()))
            AdoptOutcome(true, adoptionId = entity.id, message = "已撤销采用，目标内容已逐字节恢复（哈希校验一致）")
        }
    }

    /** Startup recovery: unfinished attempts go to RESULT_REVIEW; NEVER reruns, never charges, never rewrites files. */
    suspend fun recoverOnStartup(): Int = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val unfinished = db.trialAttemptDao().getByStatus(TrialStatuses.RUNNING)
        for (att in unfinished) {
            val msg = "进程重启恢复：上次试做未确认结束，已转结果待核对；绝不自动重发、续费或重复写入"
            db.trialAttemptDao().upsert(att.copy(status = TrialStatuses.RESULT_REVIEW, error = msg, finishedAt = now))
            val br = db.trialBranchDao().get(att.branchId)
            if (br != null && br.status == TrialStatuses.RUNNING) {
                db.trialBranchDao().upsert(br.copy(status = TrialStatuses.RESULT_REVIEW, error = msg, updatedAt = now))
            }
        }
        // Also recover branches stuck RUNNING without an attempt row (legacy crash window)
        for (group in db.trialGroupDao().getAll()) {
            for (br in db.trialBranchDao().getByGroup(group.id)) {
                if (br.status == TrialStatuses.RUNNING && unfinished.none { it.branchId == br.id }) {
                    val msg = "进程重启恢复：分支处于未确认 RUNNING 状态，已转结果待核对；不会自动重跑"
                    db.trialBranchDao().upsert(br.copy(status = TrialStatuses.RESULT_REVIEW, error = msg, updatedAt = now))
                }
            }
        }
        // Clean orphan trial sandbox directories under trialWorkRoot only (attempt-* or legacy side-xxxxxx dirs)
        val workRoot = trialWorkRootProvider()
        var cleaned = 0
        runCatching {
            val groupDirs = workRoot.listFiles { f -> f.isDirectory } ?: emptyArray()
            for (gd in groupDirs) {
                val subs = gd.listFiles { f -> f.isDirectory } ?: emptyArray()
                for (sub in subs) {
                    if (sub.name.startsWith("attempt-") || sub.name.matches(Regex("[AB]-[0-9a-fA-F]{6,}"))) {
                        if (sub.deleteRecursively()) cleaned++
                    }
                }
                if (gd.listFiles().isNullOrEmpty()) gd.delete()
            }
        }
        unfinished.size
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
