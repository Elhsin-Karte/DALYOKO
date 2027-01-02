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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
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
    private val baseUrlProvider: (String) -> String = { "" },
    private val credentialVersionProvider: (String) -> String = { "" },
    private val baselineWriteHook: ((String) -> Unit)? = null,
    private val adoptBeforeWriteHook: ((String) -> Unit)? = null,
    private val adoptAfterWriteBeforeCommitHook: ((String) -> Unit)? = null,
) {
    private val budgetDao: BudgetDao get() = db.budgetDao()
    private val adoptMutex = Mutex()
    private val branchLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    // Cache resolved root per manager instance so helpers that call branchFilesRoot()/journal dirs multiple times
    // within one commit share one directory even when a caller supplies a non-idempotent provider lambda.
    private val trialResultRoot: File by lazy { trialResultRootProvider() }
    private val cardGenerator = TrialResultCardGenerator(db) { trialResultRoot }
    private val json = Json { ignoreUnknownKeys = true }
    internal var snapshotSwapHookForTest: ((String) -> Unit)? = null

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

    private fun baselinesRoot(): File = File(trialResultRoot, "baselines")
    private fun branchFilesRoot(): File = File(trialResultRoot, "branch-files")

    private sealed interface TrialEnvLoadResult {
        data class Valid(val obj: kotlinx.serialization.json.JsonObject) : TrialEnvLoadResult
        data object LegacyMissing : TrialEnvLoadResult
        data class Corrupted(val reason: String) : TrialEnvLoadResult
    }

    private fun internalTrialEnvFile(dir: File): File = File(File(dir, ".dalyoko-internal"), "environment.json")

    private fun writeTrialEnvToDir(dir: File, envJson: String) {
        val metaDir = File(dir, ".dalyoko-internal").apply { mkdirs() }
        val target = File(metaDir, "environment.json")
        val tmp = File(metaDir, "environment.json.tmp-${UUID.randomUUID().toString().take(6)}")
        tmp.writeText(envJson, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(envJson, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun parseTrialEnvObject(text: String): kotlinx.serialization.json.JsonObject? = runCatching {
        val obj = json.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject ?: return@runCatching null
        val pid = obj["profileId"]?.jsonPrimitive?.contentOrNull
        val mdl = obj["model"]?.jsonPrimitive?.contentOrNull
        if (pid.isNullOrBlank() || mdl.isNullOrBlank() || obj["demoMode"] == null || obj["demoMode"] is kotlinx.serialization.json.JsonNull) {
            return@runCatching null
        }
        obj
    }.getOrNull()

    private fun readTrialEnvironment(dir: File, isUserBaselinePath: (String) -> Boolean): TrialEnvLoadResult {
        val newFile = internalTrialEnvFile(dir)
        val newMetaDir = File(dir, ".dalyoko-internal")
        if (newMetaDir.isDirectory || newFile.exists()) {
            val text = runCatching { if (newFile.isFile) newFile.readText(Charsets.UTF_8) else null }.getOrNull()
                ?: return TrialEnvLoadResult.Corrupted("内部环境配置文件缺失或不可读")
            val obj = parseTrialEnvObject(text) ?: return TrialEnvLoadResult.Corrupted("内部环境 JSON 损坏或缺少必要字段")
            return TrialEnvLoadResult.Valid(obj)
        }
        val legacy = File(dir, ".trial-env.json")
        if (legacy.isFile && !isUserBaselinePath(".trial-env.json")) {
            val text = runCatching { legacy.readText(Charsets.UTF_8) }.getOrNull()
                ?: return TrialEnvLoadResult.Corrupted("旧版环境文件不可读")
            val obj = parseTrialEnvObject(text) ?: return TrialEnvLoadResult.Corrupted("旧版环境 JSON 损坏")
            return TrialEnvLoadResult.Valid(obj)
        }
        return TrialEnvLoadResult.LegacyMissing
    }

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

        // Freeze baseline ONCE per trial group before any branch executes, together with model/provider/demo env.
        val isDemo = demoModeProvider()
        val frozenProfileId = profileIdProvider()
        val frozenModel = modelProvider()
        val envJson = buildJsonObject {
            put("profileId", frozenProfileId)
            put("model", frozenModel)
            put("baseUrl", baseUrlProvider(frozenProfileId))
            put("credentialVersion", credentialVersionProvider(frozenProfileId))
            put("demoMode", isDemo)
            put("budgetLimitMicros", group.sharedBudgetLimitMicros)
            put("maxRequests", group.sharedMaxRequests)
        }.toString()
        val srcWs = if (isDemo) demoWorkspaceProvider() else baseWorkspaceProvider()
        val srcKey = if (isDemo) "demo" else "default"
        freezeBaselineSnapshot(gid, srcWs, srcKey, envJson)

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
    private suspend fun freezeBaselineSnapshot(groupId: String, srcWs: WorkspaceFiles, srcKey: String, envJson: String? = null) {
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
            if (envJson != null) {
                writeTrialEnvToDir(tmpDir, envJson)
                for (r in rows) {
                    if (!r.included) continue
                    val chk = tmpWs.readBytesIfExists(r.relativePath, MAX_BASELINE_FILE_BYTES)
                    if (chk == null || com.example.dalyoko.harness.sha256HexBytes(chk) != r.sha256) {
                        throw java.io.IOException("写入内部元数据后冻结用户文件哈希不一致，拒绝提交损坏基准：${r.relativePath}")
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

        var envObj: kotlinx.serialization.json.JsonObject? = null
        when (val loaded = readTrialEnvironment(frozenDir) { rel -> includedBaselineFiles.any { it.relativePath == rel } }) {
            is TrialEnvLoadResult.Valid -> envObj = loaded.obj
            is TrialEnvLoadResult.Corrupted -> {
                return@withContext failBeforeAttemptWithoutSandbox(
                    group, branch,
                    "试做环境配置损坏：${loaded.reason}，已停止运行且未发起模型请求（不会自动采用当前环境）",
                )
            }
            TrialEnvLoadResult.LegacyMissing -> {
                val legacyPid = profileIdProvider()
                val legacyJson = buildJsonObject {
                    put("profileId", legacyPid)
                    put("model", modelProvider())
                    put("baseUrl", baseUrlProvider(legacyPid))
                    put("credentialVersion", credentialVersionProvider(legacyPid))
                    put("demoMode", demoModeProvider())
                    put("budgetLimitMicros", group.sharedBudgetLimitMicros)
                    put("maxRequests", group.sharedMaxRequests)
                }.toString()
                runCatching { writeTrialEnvToDir(frozenDir, legacyJson) }
                envObj = parseTrialEnvObject(legacyJson)
            }
        }
        val envProfileId = envObj?.get("profileId")?.jsonPrimitive?.contentOrNull ?: profileIdProvider()
        val envModel = envObj?.get("model")?.jsonPrimitive?.contentOrNull ?: modelProvider()
        val envBaseUrl = envObj?.get("baseUrl")?.jsonPrimitive?.contentOrNull.orEmpty()
        val envCredVer = envObj?.get("credentialVersion")?.jsonPrimitive?.contentOrNull.orEmpty()
        val envDemo = envObj?.get("demoMode")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: demoModeProvider()
        if (demoModeProvider() != envDemo) {
            return@withContext failBeforeAttemptWithoutSandbox(
                group, branch,
                "试做演示环境与创建时不一致（创建时演示=$envDemo，当前=${demoModeProvider()}），已停止运行且未发起模型请求；请切回创建时的演示环境后重跑",
            )
        }
        if (envBaseUrl.isNotBlank() && baseUrlProvider(envProfileId) != envBaseUrl) {
            return@withContext failBeforeAttemptWithoutSandbox(
                group, branch, "试做服务商接口地址自创建后已变更，已停止运行且未发起模型请求；请确认端点后新建试做组",
            )
        }
        if (credentialVersionProvider(envProfileId) != envCredVer) {
            return@withContext failBeforeAttemptWithoutSandbox(
                group, branch, "试做服务商凭据版本自创建后已变更，已停止运行且未发起模型请求；请重新确认凭据后新建试做组",
            )
        }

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
        val model = envModel
        val profileId = envProfileId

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
            val parentForUser = expectedLeaf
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
                expectedDemoMode = envDemo,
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
        } catch (c: CancellationException) {
            cancelled = true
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
        var postCommitSnapshotReview = false
        val journalFile = branchFileJournalFile(originalBranch.id)
        var stagedSnapshotDir: File? = null
        val newChanges = ArrayList<TrialFileChangeEntity>()
        val persistedRows = ArrayList<Pair<String, ByteArray>>()
        val maxSnapshotBytes = 32L * 1024 * 1024
        var persistedSnapshotBytes = 0L

        fun addSnapshotFile(rel: String, bytes: ByteArray) {
            if (persistedSnapshotBytes + bytes.size <= maxSnapshotBytes) {
                persistedRows += rel to bytes
                persistedSnapshotBytes += bytes.size
            } else {
                runtimeSkipped[rel] = "超出试做持久快照 32 MiB 累计容量上限，已保留差异记录但未纳入全量持久副本以限制内存占用"
            }
        }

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
                    if (TrialFormatChecks.isUtf8Text(baseBytes) && TrialFormatChecks.isUtf8Text(trialBytes)) {
                        val bText = TrialFormatChecks.strictUtf8(baseBytes)!!
                        val tText = TrialFormatChecks.strictUtf8(trialBytes)!!
                        val segs = TrialSegmentCodec.computeSegments(bText, tText)
                        newChanges += TrialFileChangeEntity(
                            id = UUID.randomUUID().toString(), branchId = originalBranch.id, relativePath = rel,
                            changeType = TrialChangeTypes.MODIFIED, baseHash = sha256Hex(baseBytes),
                            segmentsJson = TrialSegmentCodec.encode(segs), updatedAt = now,
                        )
                    } else {
                        // Binary / non-UTF-8: preserve raw bytes in durable branch snapshot; never lossy UTF-8 conversion.
                        newChanges += TrialFileChangeEntity(
                            id = UUID.randomUUID().toString(), branchId = originalBranch.id, relativePath = rel,
                            changeType = TrialChangeTypes.BINARY_MODIFIED, baseHash = sha256Hex(baseBytes),
                            segmentsJson = "[]", updatedAt = now,
                        )
                    }
                    addSnapshotFile(rel, trialBytes)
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
                if (TrialFormatChecks.isUtf8Text(trialBytes)) {
                    val tText = TrialFormatChecks.strictUtf8(trialBytes)!!
                    val segs = TrialSegmentCodec.computeSegments("", tText)
                    newChanges += TrialFileChangeEntity(
                        id = UUID.randomUUID().toString(), branchId = originalBranch.id, relativePath = rel,
                        changeType = TrialChangeTypes.CREATED, baseHash = null,
                        segmentsJson = TrialSegmentCodec.encode(segs), updatedAt = now,
                    )
                } else {
                    newChanges += TrialFileChangeEntity(
                        id = UUID.randomUUID().toString(), branchId = originalBranch.id, relativePath = rel,
                        changeType = TrialChangeTypes.BINARY_CREATED, baseHash = null,
                        segmentsJson = "[]", updatedAt = now,
                    )
                }
                addSnapshotFile(rel, trialBytes)
            }

                snapshotSwapHookForTest?.invoke("beforeDeltaDbCommit")
            // N84: stage & verify durable snapshot bytes and write pending journal BEFORE committing DB deltas,
            // so pre-DB failures never touch old DB rows or the old branch-files directory.
            val genId = UUID.randomUUID().toString().replace("-", "").take(16)
            val stagedDir = File(branchFilesRoot(), "${originalBranch.id}.tmp-$genId")
            val plannedBackupDir = File(branchFilesRoot(), "${originalBranch.id}.bak-$genId")
            val newHashes = LinkedHashMap<String, String>()
            for ((rel, bytes) in persistedRows) newHashes[rel] = sha256Hex(bytes)
            val oldRowsForJournal = db.trialFileChangeDao().getByBranch(originalBranch.id)
            writeAndVerifySnapshotDir(stagedDir, persistedRows, newHashes)
            stagedSnapshotDir = stagedDir
            writeBranchFileJournal(
                journalFile, originalBranch.id, stagedDir.name, plannedBackupDir.name,
                newHashes, newChanges.map { it.id }, oldRowsForJournal,
                oldHashes = collectDirHashes(branchSnapshotDir(originalBranch.id)),
            )
            // Atomic replacement of branch deltas: either all new deltas persist or old persisted deltas roll back intact.
            db.withTransaction {
                val oldRows = db.trialFileChangeDao().getByBranch(originalBranch.id)
                for (old in oldRows) db.trialFileChangeDao().deleteForPath(originalBranch.id, old.relativePath)
                for (row in newChanges) db.trialFileChangeDao().upsert(row)
            }
        } catch (e: Exception) {
            deltaError = "增量落库或快照暂存失败：${e.message?.take(200)}"
            runCatching { stagedSnapshotDir?.let { makeTreeWritableAndDelete(it) } }
            runCatching { if (journalFile.exists()) journalFile.delete() }
        }

        // Persist verifiable branch file snapshots AFTER DB delta commit with journal-guided reconciliation on failure.
        if (deltaError == null) {
            try {
                snapshotSwapHookForTest?.invoke("afterDeltaDbCommit")
                val info = readBranchFileJournal(journalFile)
                    ?: throw java.io.IOException("持久副本提交日志读取失败，无法安全执行目录替换")
                val tmpDir = File(branchFilesRoot(), info.tmpDirName)
                val backupDir = File(branchFilesRoot(), info.backupDirName)
                val finalDir = branchSnapshotDir(originalBranch.id)
                swapVerifiedTmpToFinal(tmpDir, finalDir, backupDir)
                if (!dirMatchesManifest(finalDir, info.newHashes)) {
                    throw java.io.IOException("目录替换后正式快照内容哈希校验未通过")
                }
                if (backupDir.exists()) makeTreeWritableAndDelete(backupDir)
                cleanBranchLeftoverDirs(originalBranch.id)
                runCatching { journalFile.delete() }
            } catch (e: Exception) {
                postCommitSnapshotReview = true
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { reconcileBranchFileJournalFile(journalFile) }
                }
                deltaError = "分支文件持久副本写入失败（已按提交日志核对并消除跨版本混合）：${e.message?.take(140)}"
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
                status = if (cancelled || timedOut || postCommitSnapshotReview) TrialStatuses.RESULT_REVIEW else TrialStatuses.FAILED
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
        val hashes = LinkedHashMap<String, String>()
        for ((rel, bytes) in files) hashes[rel] = sha256Hex(bytes)
        val tmp = File(root, "$branchId.tmp-${UUID.randomUUID().toString().take(8)}")
        val final = branchSnapshotDir(branchId)
        val backup = File(root, "$branchId.bak-${UUID.randomUUID().toString().take(8)}")
        var oldMovedToBackup = false
        try {
            writeAndVerifySnapshotDir(tmp, files, hashes)
            if (final.exists()) {
                if (!final.renameTo(backup)) {
                    throw java.io.IOException("无法将旧快照暂存为备份目录（原快照完整保留）：$branchId")
                }
                oldMovedToBackup = true
            }
            if (!tmp.renameTo(final)) {
                throw java.io.IOException("无法将新快照临时目录重命名为正式目录，旧快照保留在备份目录待恢复：$branchId")
            }
            if (!dirMatchesManifest(final, hashes)) {
                throw java.io.IOException("新快照目录重命名后哈希校验未通过")
            }
            if (oldMovedToBackup && backup.exists()) {
                makeTreeWritableAndDelete(backup)
                oldMovedToBackup = false
            }
        } catch (t: Throwable) {
            runCatching { makeTreeWritableAndDelete(tmp) }
            if (oldMovedToBackup && backup.exists() && !final.exists()) {
                runCatching {
                    if (!backup.renameTo(final)) {
                        final.mkdirs()
                        for (f in backup.listFiles().orEmpty()) f.copyRecursively(File(final, f.name), overwrite = true)
                    }
                }
            }
            throw t
        }
    }

    private data class BranchFileJournalInfo(
        val branchId: String,
        val tmpDirName: String,
        val backupDirName: String,
        val newHashes: Map<String, String>,
        val newRowIds: Set<String>,
        val oldRowIds: Set<String>,
        val oldRows: List<TrialFileChangeEntity>,
        val oldHashes: Map<String, String>? = null,
    )

    private fun branchFilesJournalDir(): File = File(trialResultRoot, "branch-file-journals")

    private fun branchFileJournalFile(branchId: String): File =
        File(branchFilesJournalDir(), "$branchId.json")

    private fun writeTextDurably(file: File, text: String) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        file.parentFile?.mkdirs()
        java.io.FileOutputStream(tmp).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
            fos.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            file.writeText(text, Charsets.UTF_8)
            runCatching { tmp.delete() }
        }
    }

    private fun writeBranchFileJournal(
        file: File,
        branchId: String,
        tmpDirName: String,
        backupDirName: String,
        newHashes: Map<String, String>,
        newRowIds: List<String>,
        oldRows: List<TrialFileChangeEntity>,
        oldHashes: Map<String, String> = emptyMap(),
    ) {
        val obj = buildJsonObject {
            put("v", JsonPrimitive(1))
            put("branchId", JsonPrimitive(branchId))
            put("tmpDirName", JsonPrimitive(tmpDirName))
            put("backupDirName", JsonPrimitive(backupDirName))
            put("newFiles", buildJsonObject { for ((k, v) in newHashes) put(k, JsonPrimitive(v)) })
            put("oldFiles", buildJsonObject { for ((k, v) in oldHashes) put(k, JsonPrimitive(v)) })
            put("newRowIds", buildJsonArray { for (id in newRowIds) add(JsonPrimitive(id)) })
            put("oldRowIds", buildJsonArray { for (r in oldRows) add(JsonPrimitive(r.id)) })
            put("oldRows", buildJsonArray {
                for (r in oldRows) {
                    add(buildJsonObject {
                        put("id", JsonPrimitive(r.id))
                        put("branchId", JsonPrimitive(r.branchId))
                        put("relativePath", JsonPrimitive(r.relativePath))
                        put("changeType", JsonPrimitive(r.changeType))
                        put("baseHash", r.baseHash?.let { JsonPrimitive(it) } ?: JsonNull)
                        put("segmentsJson", JsonPrimitive(r.segmentsJson))
                        put("updatedAt", JsonPrimitive(r.updatedAt))
                    })
                }
            })
        }
        writeTextDurably(file, obj.toString())
    }

    private fun readBranchFileJournal(file: File): BranchFileJournalInfo? {
        if (!file.isFile) return null
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        return runCatching {
            val branchId = obj["branchId"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            if (branchId.contains('/') || branchId.contains('\\') || branchId.contains("..")) return@runCatching null
            val tmpName = obj["tmpDirName"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val bakName = obj["backupDirName"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val tmpOk = tmpName.startsWith("$branchId.tmp-") && !tmpName.contains('/') && !tmpName.contains('\\') && !tmpName.contains("..")
            val bakOk = bakName.startsWith("$branchId.bak-") && !bakName.contains('/') && !bakName.contains('\\') && !bakName.contains("..")
            if (!tmpOk || !bakOk) return@runCatching null
            val newHashes = LinkedHashMap<String, String>()
            val nf = obj["newFiles"] as? JsonObject ?: return@runCatching null
            for ((k, v) in nf) {
                if (k.isBlank() || k.startsWith('/') || k.contains('\\') || k.split('/').any { it == ".." }) return@runCatching null
                val hash = (v as? JsonPrimitive)?.contentOrNull ?: return@runCatching null
                newHashes[k] = hash
            }
            val newRowIds = (obj["newRowIds"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
            val oldRowIds = (obj["oldRowIds"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
            val oldRows = ArrayList<TrialFileChangeEntity>()
            for (el in (obj["oldRows"] as? JsonArray).orEmpty()) {
                val o = el as? JsonObject ?: return@runCatching null
                val bh = o["baseHash"]
                oldRows += TrialFileChangeEntity(
                    id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null,
                    branchId = o["branchId"]?.jsonPrimitive?.contentOrNull ?: branchId,
                    relativePath = o["relativePath"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null,
                    changeType = o["changeType"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null,
                    baseHash = if (bh == null || bh is JsonNull) null else (bh as? JsonPrimitive)?.contentOrNull,
                    segmentsJson = o["segmentsJson"]?.jsonPrimitive?.contentOrNull ?: "[]",
                    updatedAt = o["updatedAt"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
                )
            }
            val oldHashes: Map<String, String>? = (obj["oldFiles"] as? JsonObject)?.let { oo ->
                val m = LinkedHashMap<String, String>()
                for ((k, v) in oo) m[k] = (v as? JsonPrimitive)?.contentOrNull ?: return@runCatching null
                m
            }
            BranchFileJournalInfo(branchId, tmpName, bakName, newHashes, newRowIds, oldRowIds, oldRows, oldHashes)
        }.getOrNull()
    }

    private fun writeAndVerifySnapshotDir(targetDir: File, files: List<Pair<String, ByteArray>>, expectedHashes: Map<String, String>) {
        targetDir.mkdirs()
        for ((rel, bytes) in files) {
            val f = File(targetDir, rel).canonicalFile
            if (!f.path.startsWith(targetDir.canonicalPath + File.separator)) {
                throw java.io.IOException("持久副本路径越界：$rel")
            }
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
        }
        if (!dirMatchesManifest(targetDir, expectedHashes)) {
            throw java.io.IOException("暂存快照目录内容校验失败（文件缺失、数量不符或哈希不一致）")
        }
    }

    private fun collectDirHashes(dir: File): Map<String, String> {
        if (!dir.isDirectory) return emptyMap()
        val rootCanon = runCatching { dir.canonicalFile }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (f in dir.walkTopDown().filter { it.isFile }.toList().sortedBy { it.absolutePath }) {
            val canon = runCatching { f.canonicalFile }.getOrNull() ?: continue
            if (!canon.path.startsWith(rootCanon.path + File.separator)) continue
            val rel = canon.path.removePrefix(rootCanon.path + File.separator).replace(File.separatorChar, '/')
            val sha = runCatching { com.example.dalyoko.harness.sha256Hex(canon) }.getOrNull() ?: continue
            out[rel] = sha
        }
        return out
    }

    private fun dirMatchesManifest(dir: File, expectedHashes: Map<String, String>): Boolean {
        if (!dir.isDirectory) return false
        val rootCanon = runCatching { dir.canonicalFile }.getOrNull() ?: return false
        val actualFiles = dir.walkTopDown().filter { it.isFile }.toList()
        if (actualFiles.size != expectedHashes.size) return false
        val actualRels = HashSet<String>()
        for (f in actualFiles) {
            val canon = runCatching { f.canonicalFile }.getOrNull() ?: return false
            if (!canon.path.startsWith(rootCanon.path + File.separator)) return false
            actualRels.add(canon.path.removePrefix(rootCanon.path + File.separator).replace(File.separatorChar, '/'))
        }
        if (actualRels != expectedHashes.keys.toSet()) return false
        for ((rel, expectedSha) in expectedHashes) {
            val target = File(dir, rel).canonicalFile
            if (!target.isFile) return false
            val sha = runCatching { sha256Hex(target.readBytes()) }.getOrNull() ?: return false
            if (sha != expectedSha) return false
        }
        return true
    }

    private fun swapVerifiedTmpToFinal(tmpDir: File, finalDir: File, backupDir: File) {
        branchFilesRoot().apply { mkdirs() }
        var oldMoved = false
        try {
            if (finalDir.exists()) {
                if (!finalDir.renameTo(backupDir)) throw java.io.IOException("无法将旧快照暂存为备份目录（原快照完整保留）")
                oldMoved = true
            }
            if (!tmpDir.renameTo(finalDir)) throw java.io.IOException("无法将新快照暂存目录重命名为正式目录")
        } catch (t: Throwable) {
            if (oldMoved && backupDir.exists() && !finalDir.exists()) {
                runCatching { backupDir.renameTo(finalDir) }
            }
            throw t
        }
    }

    private fun cleanBranchLeftoverDirs(branchId: String) {
        val root = branchFilesRoot()
        val entries = root.listFiles() ?: return
        for (f in entries) {
            val n = f.name
            if (n.startsWith("$branchId.tmp-") || n.startsWith("$branchId.bak-")) {
                makeTreeWritableAndDelete(f)
            }
        }
    }

    private suspend fun markBranchResultReviewSafe(branchId: String, reason: String) {
        runCatching {
            val br = db.trialBranchDao().get(branchId) ?: return@runCatching
            db.trialBranchDao().upsert(br.copy(status = TrialStatuses.RESULT_REVIEW, error = reason.take(240), updatedAt = System.currentTimeMillis()))
        }
    }

    private suspend fun restoreOldDirectoryToFinal(
        branchId: String,
        oldCandidates: List<File>,
        expectedOld: Map<String, String>? = null,
    ): Boolean {
        val finalDir = branchSnapshotDir(branchId)
        val canonFinal = runCatching { finalDir.canonicalFile }.getOrNull() ?: return false
        if (expectedOld != null && dirMatchesManifest(finalDir, expectedOld)) return true
        val validCand = oldCandidates.firstOrNull { cand ->
            cand.isDirectory && runCatching { cand.canonicalFile != canonFinal }.getOrDefault(false) && when {
                expectedOld != null -> dirMatchesManifest(cand, expectedOld)
                else -> collectDirHashes(cand).isNotEmpty()
            }
        } ?: return false
        val expectedForCand = expectedOld ?: collectDirHashes(validCand)
        if (expectedOld == null && expectedForCand.isEmpty()) return false
        val root = branchFilesRoot().apply { mkdirs() }
        val stage = File(root, "$branchId.restore-${UUID.randomUUID().toString().take(8)}")
        val quarantine = File(root, "$branchId.bak-quarantine-${UUID.randomUUID().toString().take(8)}")
        return try {
            stage.mkdirs()
            for (child in validCand.listFiles().orEmpty()) child.copyRecursively(File(stage, child.name), overwrite = true)
            if (!dirMatchesManifest(stage, expectedForCand)) {
                runCatching { makeTreeWritableAndDelete(stage) }
                false
            } else {
                val movedAside = !finalDir.exists() || finalDir.renameTo(quarantine)
                if (!movedAside) {
                    runCatching { makeTreeWritableAndDelete(stage) }
                    false
                } else {
                    val moved = stage.renameTo(finalDir)
                    if (!moved && stage.isDirectory) {
                        finalDir.mkdirs()
                        for (child in stage.listFiles().orEmpty()) child.copyRecursively(File(finalDir, child.name), overwrite = true)
                    }
                    if (dirMatchesManifest(finalDir, expectedForCand)) {
                        if (quarantine.exists()) runCatching { makeTreeWritableAndDelete(quarantine) }
                        runCatching { if (stage.exists()) makeTreeWritableAndDelete(stage) }
                        true
                    } else {
                        if (quarantine.exists()) {
                            runCatching { makeTreeWritableAndDelete(finalDir) }
                            quarantine.renameTo(finalDir)
                        }
                        false
                    }
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            runCatching { if (!finalDir.exists() && quarantine.exists()) quarantine.renameTo(finalDir) }
            false
        }
    }

    private suspend fun reconcileBranchFileJournalFile(jf: File): Boolean = withContext(Dispatchers.IO) {
        if (!jf.isFile) return@withContext true
        val info = readBranchFileJournal(jf)
        if (info == null) {
            markBranchResultReviewSafeFromUnknownJournal(jf)
            return@withContext false
        }
        val root = branchFilesRoot()
        val finalDir = branchSnapshotDir(info.branchId)
        val tmpDir = File(root, info.tmpDirName)
        val backupDir = File(root, info.backupDirName)
        val curIds = db.trialFileChangeDao().getByBranch(info.branchId).map { it.id }.toSet()
        val dbCommitted = (info.newRowIds.isNotEmpty() && curIds.containsAll(info.newRowIds)) ||
            (info.newRowIds.isEmpty() && curIds.isEmpty() && info.oldRowIds.isNotEmpty())
        val dbNotCommitted = !dbCommitted && (curIds == info.oldRowIds || (info.newRowIds.isEmpty() && info.oldRowIds.isEmpty() && curIds.isEmpty()))

        when {
            dbNotCommitted -> {
                val preCands = (listOfNotNull(backupDir.takeIf { it.isDirectory }) +
                    root.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("${info.branchId}.bak-") })
                    .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                val oldRestored = restoreOldDirectoryToFinal(info.branchId, preCands, info.oldHashes)
                if (oldRestored && finalDir.isDirectory) {
                    cleanBranchLeftoverDirs(info.branchId)
                    runCatching { jf.delete() }
                    return@withContext true
                }
                markBranchResultReviewSafe(info.branchId, "试做快照未提交数据库增量且旧目录无法按清单核验，已原样保留现场与日志")
                return@withContext false
            }
            dbCommitted -> {
                if (dirMatchesManifest(finalDir, info.newHashes)) {
                    cleanBranchLeftoverDirs(info.branchId)
                    runCatching { jf.delete() }
                    markBranchResultReviewSafe(info.branchId, "试做快照替换曾中断：已核实正式目录为已提交版本且与数据库增量一致，标记待核对")
                    return@withContext true
                }
                if (dirMatchesManifest(tmpDir, info.newHashes)) {
                    val oldCopyBak = File(root, "${info.branchId}.bak-oldmove-${UUID.randomUUID().toString().take(8)}")
                    var oldSavedAside = false
                    if (finalDir.exists()) {
                        if (finalDir.renameTo(oldCopyBak)) oldSavedAside = true
                    }
                    val moved = tmpDir.renameTo(finalDir)
                    if (!moved && tmpDir.isDirectory) {
                        finalDir.mkdirs()
                        for (child in tmpDir.listFiles().orEmpty()) child.copyRecursively(File(finalDir, child.name), overwrite = true)
                    }
                    if (dirMatchesManifest(finalDir, info.newHashes)) {
                        if (oldSavedAside && oldCopyBak.exists()) makeTreeWritableAndDelete(oldCopyBak)
                        cleanBranchLeftoverDirs(info.branchId)
                        runCatching { jf.delete() }
                        markBranchResultReviewSafe(info.branchId, "试做快照替换曾中断：已从校验通过的暂存副本恢复正式目录并与数据库增量对齐，标记待核对")
                        return@withContext true
                    }
                    if (oldSavedAside && oldCopyBak.exists()) {
                        if (finalDir.exists()) makeTreeWritableAndDelete(finalDir)
                        oldCopyBak.renameTo(finalDir)
                    }
                }
                // Fallback: restore and verify old directory by manifest FIRST, then roll back DB delta rows to match.
                val bakDirs = root.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("${info.branchId}.bak-") }
                val oldMoveLeftovers = bakDirs.filter { it.name.startsWith("${info.branchId}.bak-oldmove-") }
                val oldCandidates = (listOfNotNull(backupDir.takeIf { it.isDirectory }) + oldMoveLeftovers + bakDirs)
                    .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                val dirVerified = restoreOldDirectoryToFinal(info.branchId, oldCandidates, info.oldHashes)
                if (!dirVerified) {
                    markBranchResultReviewSafe(info.branchId, "无法确认完整恢复：缺少与旧版本清单匹配的可验证目录副本，未改动数据库、已原样保留恢复日志与全部现场")
                    return@withContext false
                }
                db.withTransaction {
                    for (cur in db.trialFileChangeDao().getByBranch(info.branchId)) {
                        db.trialFileChangeDao().deleteForPath(info.branchId, cur.relativePath)
                    }
                    for (old in info.oldRows) db.trialFileChangeDao().upsert(old)
                }
                val stillConsistent = if (info.oldHashes != null) dirMatchesManifest(finalDir, info.oldHashes) else finalDir.isDirectory
                if (stillConsistent) {
                    cleanBranchLeftoverDirs(info.branchId)
                    runCatching { jf.delete() }
                }
                markBranchResultReviewSafe(info.branchId, if (stillConsistent) "已按清单逐字节核验旧目录后将数据库与持久目录一并回滚至上一完整版本，待人工核对" else "回滚后一致性复核未通过，已保留恢复日志与现场")
                return@withContext stillConsistent
            }
            else -> {
                markBranchResultReviewSafe(info.branchId, "试做快照与数据库增量状态暂时无法唯一判定，已原样保留现场与日志，待人工核对")
                return@withContext false
            }
        }
    }

    private suspend fun markBranchResultReviewSafeFromUnknownJournal(jf: File) {
        runCatching {
            val o = json.parseToJsonElement(jf.readText(Charsets.UTF_8)).jsonObject
            val bid = o["branchId"]?.jsonPrimitive?.contentOrNull ?: return@runCatching
            markBranchResultReviewSafe(bid, "试做快照提交日志损坏，已保留现场未删除，待人工核对")
        }
    }

    private suspend fun reconcileAllBranchFileJournals() {
        withContext(Dispatchers.IO) {
            val jdir = branchFilesJournalDir()
            val files = jdir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray()
            for (jf in files) {
                runCatching { reconcileBranchFileJournalFile(jf) }
            }
            // Legacy orphan leftovers without journal: restore backup when final missing, never overwrite a non-empty final.
            runCatching {
                val root = branchFilesRoot()
                val entries = root.listFiles { f -> f.isDirectory } ?: return@runCatching
                val branchIds = HashSet<String>()
                for (f in entries) {
                    val n = f.name
                    val idxBak = n.indexOf(".bak-")
                    val idxTmp = n.indexOf(".tmp-")
                    val cut = when {
                        idxBak >= 0 && idxTmp >= 0 -> minOf(idxBak, idxTmp)
                        idxBak >= 0 -> idxBak
                        idxTmp >= 0 -> idxTmp
                        else -> -1
                    }
                    if (cut > 0) branchIds.add(n.substring(0, cut))
                }
                for (bid in branchIds) {
                    if (branchFileJournalFile(bid).exists()) continue
                    if (db.trialBranchDao().get(bid) == null) continue
                    val finalDir = branchSnapshotDir(bid)
                    if (!finalDir.isDirectory || finalDir.listFiles().isNullOrEmpty()) {
                        val bak = entries.firstOrNull { it.isDirectory && it.name.startsWith("$bid.bak-") }
                        if (bak != null) {
                            val ok = restoreOldDirectoryToFinal(bid, listOf(bak))
                            if (ok) {
                                // Remove only tmp leftovers; keep any additional bak for forensic safety.
                                for (e in root.listFiles().orEmpty()) {
                                    if (e.name.startsWith("$bid.tmp-")) makeTreeWritableAndDelete(e)
                                }
                                markBranchResultReviewSafe(bid, "启动恢复发现无日志的中断快照目录，已从备份恢复正式目录并标记待核对")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun makeTreeWritableAndDelete(file: File) {
        runCatching {
            val path = file.toPath()
            if (java.nio.file.Files.isSymbolicLink(path)) {
                if (runCatching { java.nio.file.Files.deleteIfExists(path) }.getOrDefault(false)) return@runCatching
                file.delete()
                return@runCatching
            }
            if (file.isDirectory) {
                file.setReadable(true, true)
                file.setExecutable(true, true)
                file.setWritable(true, true)
                val children = file.listFiles()
                if (children != null) {
                    for (child in children) runCatching { makeTreeWritableAndDelete(child) }
                }
            } else {
                file.setWritable(true, true)
            }
            if (file.exists() && !file.delete()) {
                runCatching { java.nio.file.Files.deleteIfExists(file.toPath()) }
            }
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
        if (TrialChangeTypes.isBinary(change.changeType)) {
            // Binary/opaque content is served exclusively from raw durable branch snapshot bytes (no UTF-8 conversion).
            return readBranchDurableSnapshotBytes(branchId, relativePath)
        }
        val segs = runCatching { TrialSegmentCodec.decodeOrThrow(change.segmentsJson) }.getOrNull() ?: return null
        if (change.changeType == TrialChangeTypes.CREATED || change.baseHash == null) {
            return runCatching { TrialSegmentCodec.applyAllSegments("", segs).toByteArray(Charsets.UTF_8) }.getOrNull()
        }
        val frozenBytes = frozenWs?.let { w -> runCatching { w.readBytesIfExists(relativePath, MAX_BASELINE_FILE_BYTES) }.getOrNull() }
        if (frozenBytes != null && change.baseHash == sha256Hex(frozenBytes)) {
            val ft = TrialFormatChecks.strictUtf8(frozenBytes) ?: return null
            return runCatching { TrialSegmentCodec.applyAllSegments(ft, segs).toByteArray(Charsets.UTF_8) }.getOrNull()
        }
        val baseWs = workspaceForSourceKey(baseline?.sourceWorkspaceKey ?: "default")
        val liveBytes = runCatching { baseWs.readBytesIfExists(relativePath, MAX_BASELINE_FILE_BYTES) }.getOrNull()
        if (liveBytes != null && sha256Hex(liveBytes) == change.baseHash) {
            val lt = TrialFormatChecks.strictUtf8(liveBytes) ?: return null
            return runCatching { TrialSegmentCodec.applyAllSegments(lt, segs).toByteArray(Charsets.UTF_8) }.getOrNull()
        }
        val persistedBytes = readBranchDurableSnapshotBytes(branchId, relativePath)
        if (persistedBytes != null) return persistedBytes
        return null
    }

    private fun readBranchDurableSnapshotBytes(branchId: String, relativePath: String): ByteArray? = runCatching {
        val root = branchSnapshotDir(branchId).canonicalFile
        val f = File(root, relativePath).canonicalFile
        if (!f.path.startsWith(root.path + File.separator) || !f.isFile) return@runCatching null
        f.readBytes()
    }.getOrNull()

    private suspend fun <T> withBranchLocks(ids: List<String>, block: suspend () -> T): T {
        val sorted = ids.distinct().sorted()
        suspend fun acquire(i: Int): T =
            if (i >= sorted.size) block()
            else branchLocks.getOrPut(sorted[i]) { Mutex() }.withLock { acquire(i + 1) }
        return acquire(0)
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
        val corruptDiffPaths = HashSet<String>()
        for (path in allPaths) {
            val bytesA = if (changesA[path]?.changeType == TrialChangeTypes.DELETED) null else resolveBranchFileContent(branchA.id, path)
            val bytesB = if (changesB[path]?.changeType == TrialChangeTypes.DELETED) null else resolveBranchFileContent(branchB.id, path)
            val chA = changesA[path]
            val chB = changesB[path]
            val isBin = TrialChangeTypes.isBinary(chA?.changeType.orEmpty()) || TrialChangeTypes.isBinary(chB?.changeType.orEmpty())
            val segsA = chA?.let {
                if (TrialChangeTypes.isBinary(it.changeType)) emptyList()
                else runCatching { TrialSegmentCodec.decodeOrThrow(it.segmentsJson) }.onFailure { corruptDiffPaths += path }.getOrDefault(emptyList())
            }.orEmpty()
            val segsB = chB?.let {
                if (TrialChangeTypes.isBinary(it.changeType)) emptyList()
                else runCatching { TrialSegmentCodec.decodeOrThrow(it.segmentsJson) }.onFailure { corruptDiffPaths += path }.getOrDefault(emptyList())
            }.orEmpty()
            val textA = bytesA?.let { TrialFormatChecks.strictUtf8(it) } ?: ""
            val textB = bytesB?.let { TrialFormatChecks.strictUtf8(it) } ?: ""
            fileDiffs += TrialFileDiff(
                relativePath = path,
                existsInA = bytesA != null,
                existsInB = bytesB != null,
                changeTypeA = chA?.changeType ?: "UNCHANGED",
                changeTypeB = chB?.changeType ?: "UNCHANGED",
                diffAB = if (isBin) emptyList() else diffTextLines(textA, textB),
                segmentsFromB = segsB,
                segmentsFromA = segsA,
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
                if (TrialChangeTypes.isBinary(chg.changeType)) {
                    val binBytes = resolveBranchFileContent(br.id, chg.relativePath)
                    verification += TrialVerificationItem(
                        side, chg.relativePath, binBytes != null,
                        if (binBytes != null) "二进制/非 UTF-8 原始字节已完整保留（${binBytes.size} B，仅支持整文件采用，不做文本编码校验）" else "二进制持久快照不可用",
                        if (binBytes != null) TrialVerificationItem.LEVEL_WARN else TrialVerificationItem.LEVEL_FAIL,
                    )
                    continue
                }
                if (chg.relativePath in corruptDiffPaths) {
                    verification += TrialVerificationItem(
                        side, chg.relativePath, false, "差异记录 JSON 损坏或结构非法，已拒绝按空修改处理（原件保持不变）", TrialVerificationItem.LEVEL_FAIL,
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
        withBranchLocks(listOf(sourceBranchId) + listOfNotNull(targetBranchId)) {
            withContext(Dispatchers.IO) {
                val sourceBranch = db.trialBranchDao().get(sourceBranchId)
                    ?: return@withContext AdoptOutcome(false, message = "来源分支不存在")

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
                if (targetBranch != null && targetBranch.status == TrialStatuses.RUNNING) {
                    return@withContext AdoptOutcome(false, message = "目标分支正在运行中，禁止合入写入，请等待执行结束后再采用")
                }
                val targetLabel = targetBranch?.let { "试做分支 ${it.side}" } ?: "真实工作区"

                val baseline = db.trialBaselineDao().get(sourceBranch.groupId)
                if (baseline == null || !File(baseline.rootPath).isDirectory) {
                    return@withContext AdoptOutcome(
                        false,
                        message = "该试做组没有可靠冻结基准（旧版本试做或基准快照已丢失），可查看与导出结果卡；写回前请重新创建并运行试做",
                    )
                }

                val baseWs = workspaceForSourceKey(baseline.sourceWorkspaceKey)
                // Read failure (e.g. directory, unreadable file) must never be conflated with file-not-found (null).
                val currentBaseBytes = try {
                    baseWs.readBytesIfExists(relativePath)
                } catch (e: Exception) {
                    return@withContext AdoptOutcome(false, message = "读取基准工作区原文件失败（非文件不存在），已中止采用，原件保持不变：${e.message?.take(100)}")
                }
                val currentBaseHash = currentBaseBytes?.let { sha256Hex(it) }
                val baseChanged = currentBaseHash != sourceChange.baseHash

                val targetBytesBefore = if (targetBranch != null) {
                    resolveBranchFileContent(targetBranch.id, relativePath)
                } else {
                    try {
                        baseWs.readBytesIfExists(relativePath)
                    } catch (e: Exception) {
                        return@withContext AdoptOutcome(false, message = "读取目标工作区原文件失败（非文件不存在），已中止采用，原件保持不变：${e.message?.take(100)}")
                    }
                }

                // Strict decode: corrupt segmentsJson is refused, never treated as an empty segment list.
                val allSourceSegs = if (!TrialChangeTypes.isBinary(sourceChange.changeType)) {
                    try {
                        TrialSegmentCodec.decodeOrThrow(sourceChange.segmentsJson)
                    } catch (e: Exception) {
                        return@withContext AdoptOutcome(false, message = "差异记录 JSON 损坏或非法，已中止采用，目标原件保持不变")
                    }
                } else emptyList()

                // Bug 01: NEVER orEmpty() on failed/null resolution — refuse write-back immediately.
                val sourceBytes = resolveBranchFileContent(sourceBranchId, relativePath)
                    ?: return@withContext AdoptOutcome(
                        false,
                        message = "无法恢复来源分支文件内容（快照缺失或差异记录损坏），已停止采用，目标原件保持不变",
                    )

                val sourceIsBinary = TrialChangeTypes.isBinary(sourceChange.changeType) || !TrialFormatChecks.isUtf8Text(sourceBytes)
                if (segmentIndices != null && segmentIndices.isEmpty()) {
                    return@withContext AdoptOutcome(false, message = "未选择任何差异段，未执行采用，目标原件保持不变")
                }
                if (segmentIndices != null && sourceIsBinary) {
                    return@withContext AdoptOutcome(false, message = "二进制/非 UTF-8 文件不支持按段文本合入，请改用整文件采用（原始字节保留）")
                }

                val targetTextBeforeStrict: String = if (segmentIndices == null || targetBytesBefore == null) ""
                    else TrialFormatChecks.strictUtf8(targetBytesBefore)
                        ?: return@withContext AdoptOutcome(false, message = "目标文件非严格 UTF-8 文本，不支持文本合入")

                // Bug 15: preview left side uses actual target content (or explicit binary size/hash summary), never "" for whole-file adopt.
                val targetPreviewBaseText: String = when {
                    targetBytesBefore == null -> ""
                    TrialFormatChecks.isUtf8Text(targetBytesBefore) -> TrialFormatChecks.strictUtf8(targetBytesBefore) ?: ""
                    else -> "（采用前目标为二进制/非 UTF-8 文件：${targetBytesBefore.size} B，sha256=${sha256Hex(targetBytesBefore)}）"
                }
                // Bug 16: detect whether target already differs from frozen base so repeated-context placement never trusts exp blindly.
                val frozenWsForMerge = frozenWorkspaceForGroupOrNull(baseline)
                val frozenBaseBytes = frozenWsForMerge?.let { w -> runCatching { w.readBytesIfExists(relativePath, MAX_BASELINE_FILE_BYTES) }.getOrNull() }
                val targetModifiedFromBase = (targetBytesBefore?.let { sha256Hex(it) }) != (frozenBaseBytes?.let { sha256Hex(it) })

                val afterBytes: ByteArray
                var adoptNote = ""
                if (segmentIndices == null) {
                    // Whole-file adopt copies exact original source bytes (text or binary).
                    afterBytes = sourceBytes
                } else {
                    if (targetBytesBefore != null && !TrialFormatChecks.isUtf8Text(targetBytesBefore)) {
                        return@withContext AdoptOutcome(false, message = "目标为二进制/非 UTF-8 文件，不支持按段文本合入，请改用整文件采用，原件未动")
                    }
                    val srcSegs = try {
                        if (segmentIndices.any { it !in allSourceSegs.indices }) throw IllegalArgumentException("段索引越界")
                        segmentIndices.distinct().sorted().map { allSourceSegs[it] }
                    } catch (e: Exception) {
                        return@withContext AdoptOutcome(false, message = "差异段索引非法，已中止采用：${e.message}")
                    }
                    val applied = TrialSegmentCodec.applySegmentsToTarget(
                        targetTextBeforeStrict, srcSegs, lenientAppend = confirmConflict,
                        targetModifiedFromBase = targetModifiedFromBase,
                    )
                    if (!applied.ok) {
                        return@withContext AdoptOutcome(
                            false, conflict = true,
                            message = applied.reason ?: "按段合入冲突，未修改目标",
                            conflictDiff = diffTextLines(targetPreviewBaseText, if (applied.ok) applied.text else targetPreviewBaseText),
                        )
                    }
                    afterBytes = applied.text.toByteArray(Charsets.UTF_8)
                    if (applied.reason != null) adoptNote = applied.reason + "；"
                }
                val finalMessage = adoptNote

                val diffPreviewText = when {
                    segmentIndices == null -> TrialFormatChecks.strictUtf8(afterBytes)
                        ?: "（采用后来源为二进制内容：${afterBytes.size} B，sha256=${sha256Hex(afterBytes)}）"
                    else -> {
                        val srcSegs = segmentIndices.filter { it in allSourceSegs.indices }.map { allSourceSegs[it] }
                        TrialSegmentCodec.applySegmentsToTarget(
                            targetTextBeforeStrict, srcSegs, lenientAppend = true,
                            targetModifiedFromBase = targetModifiedFromBase,
                        ).text
                    }
                }
                val diffPreview = diffTextLines(targetPreviewBaseText, diffPreviewText)

                if (baseChanged && !confirmConflict) {
                    return@withContext AdoptOutcome(
                        success = false, conflict = true,
                        message = "采用前重验基准版本失败：基准文件已发生变化（哈希不一致），已阻止静默覆盖（默认保留原件）。请查看冲突预览确认后再决定是否合入。",
                        conflictDiff = diffPreview,
                    )
                }

                val now = System.currentTimeMillis()
                val adoptionId = UUID.randomUUID().toString()
                val postHash = sha256Hex(afterBytes)
                val preHash = targetBytesBefore?.let { sha256Hex(it) }
                val existingTarget = if (targetBranch != null) db.trialFileChangeDao().getForPath(targetBranch.id, relativePath) else null
                val preHunksJson = existingTarget?.segmentsJson ?: "NONE"
                // Bug 14: store small preBytes (<=512 KiB) in DB to stay far below CursorWindow (~2 MiB) limits, and ALWAYS
                // persist a verified disk backup `before.bin` for every non-null pre-image (any size, branch or workspace).
                val preBytesForUndo = targetBytesBefore?.takeIf { it.size <= 512 * 1024 }

                val changeRow: TrialFileChangeEntity? = if (targetBranch != null) {
                    val frozenWs = frozenWorkspaceForGroupOrNull(baseline)
                    val frozenBytes = frozenWs?.let { w -> runCatching { w.readBytesIfExists(relativePath, MAX_BASELINE_FILE_BYTES) }.getOrNull() }
                    val rowBase = frozenBytes ?: currentBaseBytes
                    makeBranchChangeRow(
                        existingTarget?.id ?: UUID.randomUUID().toString(), targetBranch.id, relativePath, afterBytes, rowBase, now,
                    )
                } else null

                if (targetBytesBefore != null) {
                    val backupOk = try {
                        writeAdoptionPreImageBackup(adoptionId, targetBytesBefore, preHash ?: sha256Hex(targetBytesBefore))
                    } catch (e: Exception) {
                        false
                    }
                    if (!backupOk) {
                        deleteAdoptionPreImageBackup(adoptionId)
                        return@withContext AdoptOutcome(
                            false,
                            message = "采用前原文件撤销备份写入或回读哈希校验失败，已拒绝采用，目标原件保持不变",
                        )
                    }
                }

                // PREPARED undo record is persisted in DB BEFORE touching target files/change rows.
                val entityPrepared = TrialAdoptionEntity(
                    id = adoptionId, groupId = sourceBranch.groupId, sourceBranchId = sourceBranchId,
                    targetBranchId = targetBranch?.id, targetLabel = targetLabel, relativePath = relativePath,
                    baseHashAtAdopt = currentBaseHash, preHash = preHash, postHash = postHash,
                    preHunksJson = preHunksJson, preBytes = preBytesForUndo,
                    appliedIndicesJson = segmentIndices?.joinToString(",") ?: "ALL",
                    status = TrialAdoptionStatuses.PREPARED, createdAt = now,
                )
                try {
                    db.trialAdoptionDao().upsert(entityPrepared)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    withContext(kotlinx.coroutines.NonCancellable) { deleteAdoptionPreImageBackup(adoptionId) }
                    throw ce
                } catch (e: Exception) {
                    deleteAdoptionPreImageBackup(adoptionId)
                    return@withContext AdoptOutcome(false, message = "采用撤销记录落库失败，已拒绝采用并清理临时备份，目标原件未改动")
                }
                adoptBeforeWriteHook?.invoke(adoptionId)

                try {
                    if (targetBranch != null) {
                        persistSingleBranchSnapshotFile(targetBranch.id, relativePath, afterBytes)
                        db.trialFileChangeDao().upsert(changeRow!!)
                        val checkBytes = resolveBranchFileContent(targetBranch.id, relativePath)
                        if (checkBytes == null || sha256Hex(checkBytes) != postHash) {
                            throw IllegalStateException("分支采用后内容与预期哈希不一致")
                        }
                        adoptAfterWriteBeforeCommitHook?.invoke(adoptionId)
                    } else {
                        val canonical = baseWs.canonicalRelativePath(relativePath)
                        val pathLock = com.example.dalyoko.harness.WorkspacePathLocks.mutexFor(baseWs.root.canonicalPath, canonical)
                        pathLock.withLock {
                            val curNow = baseWs.readBytesIfExists(relativePath)
                            val curHashNow = curNow?.let { sha256Hex(it) }
                            if (curHashNow != preHash) {
                                throw IllegalStateException("采用前目标文件已发生变化（哈希不一致），已拒绝覆盖第三方新版本")
                            }
                            baseWs.restoreBytes(relativePath, afterBytes)
                            val written = baseWs.readBytesIfExists(relativePath)
                            if (written == null || sha256Hex(written) != postHash) {
                                throw IllegalStateException("采用写入后哈希校验不一致")
                            }
                            adoptAfterWriteBeforeCommitHook?.invoke(adoptionId)
                        }
                    }
                    db.trialAdoptionDao().upsert(entityPrepared.copy(status = TrialAdoptionStatuses.ACTIVE))
                    // Small pre-images are already stored in DB preBytes; keep disk backup only when DB preBytes omitted (large files).
                    if (preBytesForUndo != null) deleteAdoptionPreImageBackup(adoptionId)
                    val modeText = if (segmentIndices == null) "整文件采用" else "按段采用（${segmentIndices.size} 段）"
                    AdoptOutcome(true, adoptionId = adoptionId, message = finalMessage + "已完成$modeText → $targetLabel；可随时撤销恢复")
                } catch (c: kotlinx.coroutines.CancellationException) {
                    withContext(kotlinx.coroutines.NonCancellable) { rollbackPreparedAdoption(entityPrepared) }
                    throw c
                } catch (e: Exception) {
                    val rolledBack = withContext(kotlinx.coroutines.NonCancellable) {
                        runCatching { rollbackPreparedAdoption(entityPrepared) }.getOrDefault(false)
                    }
                    AdoptOutcome(
                        false, adoptionId = adoptionId,
                        message = if (rolledBack) "采用写入未完成，已自动恢复原文件并关闭撤销记录：${e.message ?: "写入异常"}"
                        else "采用写入异常且自动恢复未确认完成，已标记结果待核对（未擅自覆盖当前内容）：${e.message ?: "写入异常"}",
                    )
                }
            }
        }
    }

    private fun postHashLabel(bytes: ByteArray): String = sha256Hex(bytes).take(12)

    private fun makeBranchChangeRow(
        id: String, branchId: String, relativePath: String, afterBytes: ByteArray, rowBaseBytes: ByteArray?, now: Long,
    ): TrialFileChangeEntity {
        val rowBaseHash = rowBaseBytes?.let { sha256Hex(it) }
        val bin = !TrialFormatChecks.isUtf8Text(afterBytes) || (rowBaseBytes != null && !TrialFormatChecks.isUtf8Text(rowBaseBytes))
        if (bin) {
            return TrialFileChangeEntity(
                id = id, branchId = branchId, relativePath = relativePath,
                changeType = if (rowBaseHash == null) TrialChangeTypes.BINARY_CREATED else TrialChangeTypes.BINARY_MODIFIED,
                baseHash = rowBaseHash, segmentsJson = "[]", updatedAt = now,
            )
        }
        val baseText = rowBaseBytes?.let { TrialFormatChecks.strictUtf8(it) } ?: ""
        val afterText = TrialFormatChecks.strictUtf8(afterBytes) ?: ""
        val segs = TrialSegmentCodec.computeSegments(baseText, afterText)
        return TrialFileChangeEntity(
            id = id, branchId = branchId, relativePath = relativePath,
            changeType = if (rowBaseHash == null) TrialChangeTypes.CREATED else TrialChangeTypes.MODIFIED,
            baseHash = rowBaseHash, segmentsJson = TrialSegmentCodec.encode(segs), updatedAt = now,
        )
    }

    // ---- Verified pre-image backup storage on disk (Room v10 schema unchanged; avoids multi-MiB CursorWindow BLOB limits) ----

    private fun adoptionBackupRootDir(): File = File(trialResultRoot, "adoption-backups")

    private fun adoptionBackupDirFor(adoptionId: String): File {
        require(adoptionId.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "非法 adoptionId" }
        val root = adoptionBackupRootDir().canonicalFile
        val d = File(root, adoptionId).canonicalFile
        if (!d.path.startsWith(root.path + File.separator)) throw IllegalArgumentException("撤销备份目录越界")
        return d
    }

    private fun writeAdoptionPreImageBackup(adoptionId: String, bytes: ByteArray, expectedHash: String): Boolean = runCatching {
        val dir = adoptionBackupDirFor(adoptionId)
        dir.mkdirs()
        val target = File(dir, "before.bin").canonicalFile
        val tmp = File(dir, "before.bin.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeBytes(bytes)
            try {
                java.nio.file.Files.move(
                    tmp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        val back = target.readBytes()
        back.contentEquals(bytes) && sha256Hex(back) == expectedHash
    }.getOrDefault(false)

    private fun readVerifiedPreImageBackup(entity: TrialAdoptionEntity): ByteArray? = runCatching {
        if (entity.preHash == null) return@runCatching null
        val root = adoptionBackupRootDir().canonicalFile
        val f = File(adoptionBackupDirFor(entity.id), "before.bin").canonicalFile
        if (!f.path.startsWith(root.path + File.separator) || !f.isFile) return@runCatching null
        val bytes = f.readBytes()
        if (sha256Hex(bytes) == entity.preHash) bytes else null
    }.getOrNull()

    private fun resolvePreImageBytesForUndo(entity: TrialAdoptionEntity): ByteArray? {
        val b = entity.preBytes ?: readVerifiedPreImageBackup(entity) ?: return null
        if (entity.preHash != null && sha256Hex(b) != entity.preHash) return null
        return b
    }

    private fun deleteAdoptionPreImageBackup(adoptionId: String) {
        runCatching { adoptionBackupDirFor(adoptionId).deleteRecursively() }
    }

    private suspend fun restoreWorkspaceToPre(entity: TrialAdoptionEntity, ws: WorkspaceFiles): Boolean = runCatching {
        val canonical = ws.canonicalRelativePath(entity.relativePath)
        val lock = com.example.dalyoko.harness.WorkspacePathLocks.mutexFor(ws.root.canonicalPath, canonical)
        lock.withLock {
            val curBytes = ws.readBytesIfExists(entity.relativePath)
            val curHash = curBytes?.let { sha256Hex(it) }
            // Already at pre-image (e.g. crash before write): idempotent success, never touch disk.
            if (curHash == entity.preHash) return@withLock true
            // Only restore/delete when current file is provably THIS adoption's written version.
            if (curHash != entity.postHash) return@withLock false
            if (entity.preHash == null) {
                ws.deleteFile(entity.relativePath)
                val checkAbsent = ws.readBytesIfExists(entity.relativePath)
                return@withLock checkAbsent == null
            }
            val pre = resolvePreImageBytesForUndo(entity) ?: return@withLock false
            ws.restoreBytes(entity.relativePath, pre)
            val check = ws.readBytesIfExists(entity.relativePath)
            check != null && sha256Hex(check) == entity.preHash
        }
    }.getOrDefault(false)

    private suspend fun restoreBranchToPre(entity: TrialAdoptionEntity): Boolean = runCatching {
        val tid = entity.targetBranchId ?: return@runCatching false
        val branch = db.trialBranchDao().get(tid) ?: return@runCatching false
        val now = System.currentTimeMillis()
        val preHash = entity.preHash
        val existingTarget = db.trialFileChangeDao().getForPath(tid, entity.relativePath)
        // Capture snapshot dir once so write and verification touch the exact same directory.
        val snapDir = branchSnapshotDir(tid).canonicalFile

        val curSnapHash = readSnapshotFileInDir(snapDir, entity.relativePath)?.let { sha256Hex(it) }
        if (curSnapHash != preHash && (entity.postHash == null || curSnapHash != entity.postHash)) {
            // Current branch snapshot diverged from both pre-image and adopted post-image (concurrent external edit).
            return@runCatching false
        }

        if (preHash == null) {
            // File absent on target before adopt: remove adopted snapshot first, verify absent, then clear change row.
            val snapFile = File(snapDir, entity.relativePath).canonicalFile
            if (!snapFile.path.startsWith(snapDir.path + File.separator)) return@runCatching false
            if (snapFile.exists() && !snapFile.delete() && snapFile.exists()) return@runCatching false
            db.trialFileChangeDao().deleteForPath(tid, entity.relativePath)
            return@runCatching !snapFile.exists() && db.trialFileChangeDao().getForPath(tid, entity.relativePath) == null
        }

        val baseline = db.trialBaselineDao().get(branch.groupId)
        val frozenWs = frozenWorkspaceForGroupOrNull(baseline)
        val frozenBytes = frozenWs?.let { w -> runCatching { w.readBytesIfExists(entity.relativePath, MAX_BASELINE_FILE_BYTES) }.getOrNull() }
        val liveWs = workspaceForSourceKey(baseline?.sourceWorkspaceKey ?: "default")
        val rowBase = frozenBytes ?: runCatching { liveWs.readBytesIfExists(entity.relativePath, MAX_BASELINE_FILE_BYTES) }.getOrNull()
        val existingRowId = existingTarget?.id ?: UUID.randomUUID().toString()

        val preB = resolvePreImageBytesForUndo(entity)
        if (preB != null) {
            // 1) Write & verify raw snapshot bytes on disk BEFORE touching DB change rows.
            persistSingleBranchSnapshotFile(tid, entity.relativePath, preB, snapDir)
            val snapBack = readSnapshotFileInDir(snapDir, entity.relativePath)
            if (snapBack == null || !snapBack.contentEquals(preB) || sha256Hex(snapBack) != preHash) return@runCatching false
            // 2) Build change row preserving existing row PK (never inserts duplicate rows for same path).
            val row = makeBranchChangeRow(existingRowId, tid, entity.relativePath, preB, rowBase, now)
            db.trialFileChangeDao().upsert(row)
            val after = resolveBranchFileContent(tid, entity.relativePath)
            return@runCatching after != null && sha256Hex(after) == preHash
        }

        // Legacy record without preBytes and without disk backup: compute & verify candidate hash IN MEMORY before any write.
        val baseBytes = rowBase ?: return@runCatching false
        val candidateBytes = computeLegacyPreImageCandidate(entity, baseBytes) ?: return@runCatching false
        if (sha256Hex(candidateBytes) != preHash) return@runCatching false

        persistSingleBranchSnapshotFile(tid, entity.relativePath, candidateBytes, snapDir)
        val snapBack = readSnapshotFileInDir(snapDir, entity.relativePath) ?: return@runCatching false
        if (sha256Hex(snapBack) != preHash) return@runCatching false
        val row = makeBranchChangeRow(existingRowId, tid, entity.relativePath, candidateBytes, baseBytes, now)
        db.trialFileChangeDao().upsert(row)
        val after = resolveBranchFileContent(tid, entity.relativePath)
        after != null && sha256Hex(after) == preHash
    }.getOrDefault(false)

    private fun readSnapshotFileInDir(snapDir: File, relativePath: String): ByteArray? = runCatching {
        val root = snapDir.canonicalFile
        val f = File(root, relativePath).canonicalFile
        if (!f.path.startsWith(root.path + File.separator) || !f.isFile) return@runCatching null
        f.readBytes()
    }.getOrNull()

    private fun computeLegacyPreImageCandidate(entity: TrialAdoptionEntity, baseBytes: ByteArray): ByteArray? {
        if (!TrialFormatChecks.isUtf8Text(baseBytes)) return null
        val baseText = TrialFormatChecks.strictUtf8(baseBytes) ?: return null
        return try {
            if (entity.preHunksJson == "NONE") baseBytes
            else {
                val segs = TrialSegmentCodec.decodeOrThrow(entity.preHunksJson)
                if (segs.any { s -> s.oldLines == null && (s.newText.isEmpty() || s.oldText.isEmpty() || s.newText.endsWith('\n')) }) return null
                TrialSegmentCodec.applyAllSegments(baseText, segs).toByteArray(Charsets.UTF_8)
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun rollbackPreparedAdoption(entity: TrialAdoptionEntity): Boolean {
        val ok = if (entity.targetBranchId == null) {
            val baseline = db.trialBaselineDao().get(entity.groupId)
            restoreWorkspaceToPre(entity, workspaceForSourceKey(baseline?.sourceWorkspaceKey ?: "default"))
        } else restoreBranchToPre(entity)
        db.trialAdoptionDao().upsert(
            entity.copy(
                status = if (ok) TrialAdoptionStatuses.UNDONE else TrialAdoptionStatuses.RESULT_REVIEW,
                undoneAt = if (ok) System.currentTimeMillis() else null,
            ),
        )
        if (ok) deleteAdoptionPreImageBackup(entity.id)
        return ok
    }

    private fun persistSingleBranchSnapshotFile(branchId: String, relativePath: String, bytes: ByteArray, targetDir: File = branchSnapshotDir(branchId)) {
        val dir = targetDir.apply { mkdirs() }
        val f = File(dir, relativePath).canonicalFile
        if (!f.path.startsWith(dir.canonicalPath + File.separator)) throw IllegalArgumentException("分支持久副本路径越界")
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, ".snap-${UUID.randomUUID()}.tmp")
        try {
            tmp.writeBytes(bytes)
            try {
                java.nio.file.Files.move(
                    tmp.toPath(), f.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    suspend fun undoAdoption(adoptionId: String): AdoptOutcome = adoptMutex.withLock {
        val initial = db.trialAdoptionDao().get(adoptionId) ?: return@withLock AdoptOutcome(false, message = "采用记录不存在")
        withBranchLocks(listOfNotNull(initial.targetBranchId)) {
            withContext(Dispatchers.IO) {
                val entity = db.trialAdoptionDao().get(adoptionId) ?: return@withContext AdoptOutcome(false, message = "采用记录不存在")
                if (entity.status == TrialAdoptionStatuses.UNDONE) {
                    return@withContext AdoptOutcome(true, adoptionId = entity.id, message = "该采用已撤销（幂等，无重复副作用）")
                }

                if (entity.targetBranchId == null) {
                    val baseline = db.trialBaselineDao().get(entity.groupId)
                    val ws = workspaceForSourceKey(baseline?.sourceWorkspaceKey ?: "default")
                    val curBytes = try {
                        ws.readBytesIfExists(entity.relativePath)
                    } catch (e: Exception) {
                        return@withContext AdoptOutcome(false, message = "撤销前读取目标文件失败，未改动原件：${e.message?.take(100)}")
                    }
                    val curHash = curBytes?.let { sha256Hex(it) }
                    if (curHash == entity.preHash && entity.status != TrialAdoptionStatuses.ACTIVE) {
                        // File already at pre-adopt bytes (e.g. crash before status flip): mark UNDONE idempotently.
                        db.trialAdoptionDao().upsert(entity.copy(status = TrialAdoptionStatuses.UNDONE, undoneAt = System.currentTimeMillis()))
                        deleteAdoptionPreImageBackup(entity.id)
                        return@withContext AdoptOutcome(true, adoptionId = entity.id, message = "文件已处于采用前内容，已幂等收尾撤销记录")
                    }
                    if (curHash != entity.postHash) {
                        return@withContext AdoptOutcome(false, conflict = true, message = "目标工作区文件在采用后又被改动（哈希不一致），为避免丢失新修改未自动覆盖")
                    }
                    val ok = restoreWorkspaceToPre(entity, ws)
                    if (!ok) return@withContext AdoptOutcome(false, message = "撤销后字节校验未通过，未标记已撤销（保留撤销前备份供人工核对）")
                    db.trialAdoptionDao().upsert(entity.copy(status = TrialAdoptionStatuses.UNDONE, undoneAt = System.currentTimeMillis()))
                    deleteAdoptionPreImageBackup(entity.id)
                    AdoptOutcome(true, adoptionId = entity.id, message = "已撤销采用，目标内容已逐字节恢复（哈希校验一致）")
                } else {
                    val targetBr = db.trialBranchDao().get(entity.targetBranchId)
                    if (targetBr?.status == TrialStatuses.RUNNING) {
                        return@withContext AdoptOutcome(false, message = "目标分支正在运行中，禁止撤销写入，请等待执行结束")
                    }
                    val curBytes = resolveBranchFileContent(entity.targetBranchId, entity.relativePath)
                    val curHash = curBytes?.let { sha256Hex(it) }
                    if (curHash == entity.preHash && entity.status != TrialAdoptionStatuses.ACTIVE) {
                        db.trialAdoptionDao().upsert(entity.copy(status = TrialAdoptionStatuses.UNDONE, undoneAt = System.currentTimeMillis()))
                        deleteAdoptionPreImageBackup(entity.id)
                        return@withContext AdoptOutcome(true, adoptionId = entity.id, message = "分支文件已处于采用前内容，已幂等收尾撤销记录")
                    }
                    if (entity.postHash != null && curHash != entity.postHash) {
                        return@withContext AdoptOutcome(false, conflict = true, message = "目标分支文件在采用后又被修改，未自动覆盖")
                    }
                    val ok = restoreBranchToPre(entity)
                    if (!ok) return@withContext AdoptOutcome(false, message = "分支撤销未能通过逐字节恢复与哈希校验，未标记已撤销（撤销前原文件备份仍保留，未篡改差异记录）")
                    db.trialAdoptionDao().upsert(entity.copy(status = TrialAdoptionStatuses.UNDONE, undoneAt = System.currentTimeMillis()))
                    deleteAdoptionPreImageBackup(entity.id)
                    AdoptOutcome(true, adoptionId = entity.id, message = "已撤销采用，分支文件已逐字节恢复（哈希校验一致）")
                }
            }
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
        // N84: reconcile interrupted cross-store branch snapshot swaps (journals + legacy orphan dirs) before adoption checks.
        runCatching { reconcileAllBranchFileJournals() }
        // Reconcile PREPARED adoption rows left by process death between file write and final DB commit.
        val preparedAds = db.trialAdoptionDao().getByStatus(TrialAdoptionStatuses.PREPARED)
        for (ad in preparedAds) {
            runCatching {
                var readFailed = false
                val curBytes: ByteArray? = if (ad.targetBranchId != null) {
                    resolveBranchFileContent(ad.targetBranchId, ad.relativePath)
                } else {
                    val ws = workspaceForSourceKey(db.trialBaselineDao().get(ad.groupId)?.sourceWorkspaceKey ?: "default")
                    try {
                        ws.readBytesIfExists(ad.relativePath)
                    } catch (_: Exception) {
                        readFailed = true
                        null
                    }
                }
                when {
                    readFailed -> db.trialAdoptionDao().upsert(ad.copy(status = TrialAdoptionStatuses.RESULT_REVIEW))
                    ad.postHash != null && ad.postHash == (curBytes?.let { sha256Hex(it) }) ->
                        db.trialAdoptionDao().upsert(ad.copy(status = TrialAdoptionStatuses.ACTIVE))
                    ad.preHash == (curBytes?.let { sha256Hex(it) }) -> {
                        db.trialAdoptionDao().upsert(ad.copy(status = TrialAdoptionStatuses.UNDONE, undoneAt = now))
                        deleteAdoptionPreImageBackup(ad.id)
                    }
                    else -> db.trialAdoptionDao().upsert(ad.copy(status = TrialAdoptionStatuses.RESULT_REVIEW))
                }
            }
        }
        unfinished.size
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
