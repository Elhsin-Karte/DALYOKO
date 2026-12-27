package com.example.dalyoko.harness.trial

import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.BudgetDao
import com.example.dalyoko.data.local.BudgetPoolEntity
import com.example.dalyoko.data.local.DiffLine
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.TrialAdoptionEntity
import com.example.dalyoko.data.local.TrialAdoptionStatuses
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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

data class TrialVerificationItem(val branchSide: String, val label: String, val passed: Boolean, val detail: String)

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
) {
    private val budgetDao: BudgetDao get() = db.budgetDao()
    private val adoptMutex = Mutex()
    private val cardGenerator = TrialResultCardGenerator(db, trialResultRootProvider)

    companion object {
        val TRIAL_ALLOWED_TOOLS: Set<String> = setOf("files_list", "files_read", "files_write", "files_edit")
    }

    fun observeGroups() = db.trialGroupDao().observeAll()
    suspend fun getGroup(groupId: String): TrialGroupEntity? = db.trialGroupDao().get(groupId)
    suspend fun getBranches(groupId: String): List<TrialBranchEntity> = db.trialBranchDao().getByGroup(groupId)
    fun observeBranches(groupId: String) = db.trialBranchDao().observeByGroup(groupId)
    fun observeAdoptions(groupId: String) = db.trialAdoptionDao().observeByGroup(groupId)
    fun observeCards(groupId: String) = db.trialResultCardDao().observeByGroup(groupId)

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
        budgetDao.insertPoolIgnore(BudgetPoolEntity(poolKey, group.sharedBudgetLimitMicros, group.sharedMaxRequests, now, now))
        budgetDao.updatePool(poolKey, group.sharedBudgetLimitMicros, group.sharedMaxRequests, now)
        db.trialGroupDao().upsert(group)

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
        db.trialBranchDao().upsert(branchA)
        db.trialBranchDao().upsert(branchB)
        group to listOf(branchA, branchB)
    }

    /** Run one branch in its own isolated sandbox; persist ONLY deltas relative to baseline. */
    suspend fun executeBranch(groupId: String, branchId: String): TrialBranchEntity = withContext(Dispatchers.IO) {
        val group = db.trialGroupDao().get(groupId) ?: throw IllegalArgumentException("试做组不存在")
        var branch = db.trialBranchDao().get(branchId) ?: throw IllegalArgumentException("试做分支不存在")
        val baseWs = baseWorkspaceProvider()
        val trialDir = File(trialWorkRootProvider(), "$groupId/${branch.side}-${UUID.randomUUID().toString().take(6)}")
        val trialWs = WorkspaceFiles(trialDir)
        val now = System.currentTimeMillis()
        branch = branch.copy(status = TrialStatuses.RUNNING, updatedAt = now, error = null)
        db.trialBranchDao().upsert(branch)

        var execResult = BranchExecResult(TrialStatuses.FAILED, error = "未执行")
        try {
            copyBaselineIntoSandbox(baseWs, trialWs)
            val sourceAll = db.messageDao().getByConversation(group.sourceConversationId)
            val commonPrefix = reconstructPath(sourceAll, group.baseNodeId)
            require(commonPrefix.isNotEmpty() || group.baseNodeId.isBlank()) { "基准节点不存在，无法继承共同资料" }
            val model = modelProvider()
            val profileId = profileIdProvider()
            val userMsg = MessageEntity(
                id = UUID.randomUUID().toString(), conversationId = branch.trialConversationId,
                parentId = group.baseNodeId.ifBlank { null }, role = MessageRoles.USER, content = branch.instruction,
                provider = profileId, model = model, createdAt = System.currentTimeMillis(), status = "COMPLETED",
            )
            val plan = TurnPlan(
                conversationId = branch.trialConversationId,
                expectedLeaf = null, isNew = true, preferredModel = model, thinking = "off", taskMode = true,
                path = commonPrefix + listOf(userMsg), files = emptyList(), insertUser = true,
                permissionMode = AgentPermissionMode.AUTO_EDIT, providerProfileId = profileId,
                toolWhitelist = TRIAL_ALLOWED_TOOLS, budgetPoolKey = group.sharedPoolKey,
                customWorkspaceRoot = trialDir.absolutePath,
            )
            execResult = try {
                runBranchExecutor(branch, plan, trialWs)
            } catch (be: com.example.dalyoko.data.budget.BudgetExceededException) {
                BranchExecResult(TrialStatuses.BUDGET_STOPPED, error = be.message ?: "预算已用完，试做分支停止")
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                BranchExecResult(TrialStatuses.FAILED, summary = "", error = e.message ?: "试做运行异常")
            }
        } finally {
            recordSandboxDeltas(branch.id, baseWs, trialWs)
        }

        val runId = execResult.runId ?: branch.runId
        val resultMessage = findLastAssistantResult(branch.trialConversationId, runId)
        val ledgerEntries = runId?.let { runCatching { budgetDao.getByRun(it) }.getOrDefault(emptyList()) }.orEmpty()
        val incrementalCost = ledgerEntries.sumOf { e -> e.settledCostMicros ?: e.reservedCostMicros }
        val summary = execResult.summary.ifBlank { resultMessage?.content.orEmpty() }
        val updated = branch.copy(
            status = execResult.outcome,
            runId = runId ?: execResult.runId,
            resultSummary = summary,
            resultMessageId = resultMessage?.id ?: branch.resultMessageId,
            costMicros = incrementalCost,
            error = execResult.error,
            updatedAt = System.currentTimeMillis(),
        )
        db.trialBranchDao().upsert(updated)
        trialDir.deleteRecursively()
        updated
    }

    private suspend fun recordSandboxDeltas(branchId: String, baseWs: WorkspaceFiles, trialWs: WorkspaceFiles) {
        runCatching {
            val baseFiles = listRelativeFiles(baseWs).toSet()
            val trialFiles = listRelativeFiles(trialWs).toSet()
            val allPaths = (baseFiles + trialFiles).toSortedSet()
            val now = System.currentTimeMillis()
            for (rel in allPaths) {
                val baseBytes = runCatching { baseWs.readBytesIfExists(rel) }.getOrNull()
                val trialBytes = runCatching { trialWs.readBytesIfExists(rel) }.getOrNull()
                val baseHash = baseBytes?.let { sha256Hex(it) }
                val existing = db.trialFileChangeDao().getForPath(branchId, rel)
                val recordId = existing?.id ?: UUID.randomUUID().toString()
                when {
                    baseBytes == null && trialBytes != null -> {
                        val segs = TrialSegmentCodec.computeSegments("", String(trialBytes, Charsets.UTF_8))
                        db.trialFileChangeDao().upsert(TrialFileChangeEntity(recordId, branchId, rel, TrialChangeTypes.CREATED, null, TrialSegmentCodec.encode(segs), now))
                    }
                    baseBytes != null && trialBytes == null -> {
                        db.trialFileChangeDao().upsert(TrialFileChangeEntity(recordId, branchId, rel, TrialChangeTypes.DELETED, baseHash, "[]", now))
                    }
                    baseBytes != null && trialBytes != null && !baseBytes.contentEquals(trialBytes) -> {
                        val segs = TrialSegmentCodec.computeSegments(String(baseBytes, Charsets.UTF_8), String(trialBytes, Charsets.UTF_8))
                        db.trialFileChangeDao().upsert(TrialFileChangeEntity(recordId, branchId, rel, TrialChangeTypes.MODIFIED, baseHash, TrialSegmentCodec.encode(segs), now))
                    }
                    else -> if (existing != null) db.trialFileChangeDao().deleteForPath(branchId, rel)
                }
            }
        }
    }

    private fun listRelativeFiles(ws: WorkspaceFiles): List<String> {
        val out = ArrayList<String>()
        val queue = ArrayDeque<String>()
        queue.add(".")
        var count = 0
        while (queue.isNotEmpty() && count < 500) {
            val dir = queue.removeFirst()
            val listing = runCatching { ws.list(dir) }.getOrNull() ?: continue
            for (entry in listing.entries) {
                count++
                if (entry.isDirectory) queue.add(entry.relativePath) else out.add(entry.relativePath)
            }
        }
        return out
    }

    private fun copyBaselineIntoSandbox(baseWs: WorkspaceFiles, trialWs: WorkspaceFiles) {
        var totalBytes = 0L
        for (rel in listRelativeFiles(baseWs).take(200)) {
            val bytes = runCatching { baseWs.readBytesIfExists(rel) }.getOrNull() ?: continue
            totalBytes += bytes.size
            if (totalBytes > 32L * 1024 * 1024) break
            runCatching { trialWs.restoreBytes(rel, bytes) }
        }
    }

    private suspend fun findLastAssistantResult(trialConvId: String, runId: String?): MessageEntity? {
        val rows = db.messageDao().getByConversation(trialConvId)
            .filter { (runId == null || it.runId == runId) && it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" && decodeToolCalls(it.toolCallsJson).isEmpty() && it.content.isNotBlank() }
        return rows.lastOrNull() ?: db.messageDao().getByConversation(trialConvId)
            .filter { it.role == MessageRoles.ASSISTANT && it.status == "COMPLETED" && decodeToolCalls(it.toolCallsJson).isEmpty() && it.content.isNotBlank() }
            .lastOrNull()
    }

    suspend fun resolveBranchFileContent(branchId: String, relativePath: String): ByteArray? {
        val change = db.trialFileChangeDao().getForPath(branchId, relativePath)
            ?: return baseWorkspaceProvider().readBytesIfExists(relativePath)
        if (change.changeType == TrialChangeTypes.DELETED) return null
        val baseBytes = baseWorkspaceProvider().readBytesIfExists(relativePath)
        if (change.baseHash != null && baseBytes != null && sha256Hex(baseBytes) != change.baseHash) {
            // Baseline changed after trial: segments referencing exact oldText still applied best-effort on stored hunks
            val segs = TrialSegmentCodec.decode(change.segmentsJson)
            return TrialSegmentCodec.applySegmentsToTarget(baseBytes.toString(Charsets.UTF_8), segs).text.toByteArray(Charsets.UTF_8)
        }
        val baseText = baseBytes?.toString(Charsets.UTF_8).orEmpty()
        val segs = TrialSegmentCodec.decode(change.segmentsJson)
        return TrialSegmentCodec.applyAllSegments(baseText, segs).toByteArray(Charsets.UTF_8)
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
            verification += TrialVerificationItem(side, "分支状态", br.status == TrialStatuses.COMPLETED || br.status == TrialStatuses.BUDGET_STOPPED,
                "当前状态：${br.status}" + (br.error?.let { "（$it）" } ?: ""))
            val brChanges = db.trialFileChangeDao().getByBranch(br.id)
            if (brChanges.isEmpty()) {
                verification += TrialVerificationItem(side, "文件产物", false, "尚无文件增量改动")
            }
            for (chg in brChanges) {
                val bytes = resolveBranchFileContent(br.id, chg.relativePath)
                if (bytes == null) {
                    verification += TrialVerificationItem(side, chg.relativePath, true, "删除型变更（格式检查跳过）")
                } else {
                    val (ok, detail) = TrialFormatChecks.verifyNonPdf(chg.relativePath, bytes)
                    verification += TrialVerificationItem(side, chg.relativePath, ok, detail)
                }
            }
        }

        val costA = computeBranchCostMicros(branchA)
        val costB = computeBranchCostMicros(branchB)
        val poolEntries = runCatching { budgetDao.getByPool(group.sharedPoolKey) }.getOrDefault(emptyList())
        val sharedUsed = poolEntries.sumOf { it.settledCostMicros ?: it.reservedCostMicros }

        val srcAll = db.messageDao().getByConversation(group.sourceConversationId)
        val commonPrefixCount = reconstructPath(srcAll, group.baseNodeId).size

        return TrialCompareReport(
            group = group, branchA = branchA.copy(costMicros = costA), branchB = branchB.copy(costMicros = costB),
            answerDiff = answerDiff, fileDiffs = fileDiffs, verification = verification,
            costMicrosA = costA, costMicrosB = costB, sharedUsedMicros = sharedUsed,
            sourceInfo = TrialSourceInfo(
                sourceConversationId = group.sourceConversationId, baseNodeId = group.baseNodeId,
                commonPrefixMessageCount = commonPrefixCount, branchAConversationId = branchA.trialConversationId,
                branchBConversationId = branchB.trialConversationId, changedPaths = allPaths,
            ),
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
            val sourceChange = db.trialFileChangeDao().getForPath(sourceBranchId, relativePath)
                ?: return@withContext AdoptOutcome(false, message = "来源分支该文件没有相对基准的变化")
            val sourceBranch = db.trialBranchDao().get(sourceBranchId)
                ?: return@withContext AdoptOutcome(false, message = "来源分支不存在")
            val targetLabel = if (targetBranchId == null) "真实工作区" else {
                val tb = db.trialBranchDao().get(targetBranchId) ?: return@withContext AdoptOutcome(false, message = "目标分支不存在")
                "试做分支 ${tb.side}"
            }

            val baseWs = baseWorkspaceProvider()
            val currentBaseBytes = runCatching { baseWs.readBytesIfExists(relativePath) }.getOrNull()
            val currentBaseHash = currentBaseBytes?.let { sha256Hex(it) }
            val baseChanged = currentBaseHash != sourceChange.baseHash

            val targetBytesBefore = readTargetBytes(targetBranchId, relativePath)
            val targetTextBefore = targetBytesBefore?.toString(Charsets.UTF_8).orEmpty()

            val sourceTextFull = if (sourceChange.changeType == TrialChangeTypes.DELETED) null else resolveBranchFileContent(sourceBranchId, relativePath)?.toString(Charsets.UTF_8).orEmpty()
            val previewText = when {
                sourceChange.changeType == TrialChangeTypes.DELETED -> ""
                segmentIndices == null -> sourceTextFull.orEmpty()
                else -> TrialSegmentCodec.applySegmentsToTarget(targetTextBefore, pickSegments(sourceChange, segmentIndices)).let { r ->
                    if (r.ok) r.text else targetTextBefore + "\n…（冲突段预览）…\n" + pickSegments(sourceChange, segmentIndices).joinToString("\n") { it.newText }
                }
            }
            val diffPreview = diffTextLines(targetTextBefore, previewText)

            if (baseChanged && !confirmConflict) {
                return@withContext AdoptOutcome(
                    success = false, conflict = true,
                    message = "采用前重验基准版本失败：基准文件已发生变化（哈希不一致），已阻止静默覆盖。请查看冲突预览确认后再决定是否合入。",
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

            if (targetBranchId != null) {
                val existingTarget = db.trialFileChangeDao().getForPath(targetBranchId, relativePath)
                preHunksJson = existingTarget?.segmentsJson ?: "NONE"
                if (segmentIndices == null && !baseChanged) {
                    // Whole-file adopt from source's stored delta when base unchanged
                    val copyEntity = (existingTarget ?: TrialFileChangeEntity(adoptionId, targetBranchId, relativePath, sourceChange.changeType, sourceChange.baseHash, sourceChange.segmentsJson, now))
                        .copy(segmentsJson = sourceChange.segmentsJson, changeType = sourceChange.changeType, baseHash = sourceChange.baseHash, updatedAt = now)
                    db.trialFileChangeDao().upsert(copyEntity)
                } else {
                    if (sourceChange.changeType == TrialChangeTypes.DELETED && segmentIndices == null) {
                        db.trialFileChangeDao().upsert(TrialFileChangeEntity(existingTarget?.id ?: adoptionId, targetBranchId, relativePath, TrialChangeTypes.DELETED, sourceChange.baseHash, "[]", now))
                    } else {
                        val srcSegs = pickSegments(sourceChange, segmentIndices)
                        val applied = TrialSegmentCodec.applySegmentsToTarget(targetTextBefore, srcSegs, lenientAppend = confirmConflict)
                        if (!applied.ok) {
                            return@withContext AdoptOutcome(false, conflict = true, message = applied.reason ?: "按段合入冲突，未修改目标", conflictDiff = diffPreview)
                        }
                        val baseTextNow = currentBaseBytes?.toString(Charsets.UTF_8).orEmpty()
                        val newSegs = TrialSegmentCodec.computeSegments(baseTextNow, applied.text)
                        val newType = if (currentBaseHash == null) TrialChangeTypes.CREATED else TrialChangeTypes.MODIFIED
                        db.trialFileChangeDao().upsert(TrialFileChangeEntity(existingTarget?.id ?: adoptionId, targetBranchId, relativePath, newType, currentBaseHash, TrialSegmentCodec.encode(newSegs), now))
                        if (applied.reason != null) finalMessage = applied.reason + "；" else Unit
                    }
                }
                val afterBytes = resolveBranchFileContent(targetBranchId, relativePath)
                postHash = afterBytes?.let { sha256Hex(it) }
            } else {
                preBytes = targetBytesBefore
                when {
                    sourceChange.changeType == TrialChangeTypes.DELETED && segmentIndices == null -> {
                        baseWs.deleteFile(relativePath)
                        postHash = null
                    }
                    segmentIndices == null -> {
                        val full = sourceTextFull ?: ""
                        baseWs.restoreBytes(relativePath, full.toByteArray(Charsets.UTF_8))
                        postHash = sha256Hex(full.toByteArray(Charsets.UTF_8))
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
                targetBranchId = targetBranchId, targetLabel = targetLabel, relativePath = relativePath,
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

    private fun pickSegments(change: TrialFileChangeEntity, indices: List<Int>?): List<ChangeSegment> {
        val all = TrialSegmentCodec.decode(change.segmentsJson)
        return if (indices == null) all else indices.filter { it in all.indices }.map { all[it] }
    }

    private suspend fun readTargetBytes(targetBranchId: String?, relativePath: String): ByteArray? =
        if (targetBranchId != null) resolveBranchFileContent(targetBranchId, relativePath)
        else baseWorkspaceProvider().readBytesIfExists(relativePath)

    suspend fun undoAdoption(adoptionId: String): AdoptOutcome = adoptMutex.withLock {
        withContext(Dispatchers.IO) {
            val entity = db.trialAdoptionDao().get(adoptionId) ?: return@withContext AdoptOutcome(false, message = "采用记录不存在")
            if (entity.status == TrialAdoptionStatuses.UNDONE) return@withContext AdoptOutcome(true, message = "该采用已撤销（幂等，无重复副作用）")

            if (entity.targetBranchId == null) {
                val ws = baseWorkspaceProvider()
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
                } else {
                    val type = existing?.changeType ?: TrialChangeTypes.MODIFIED
                    db.trialFileChangeDao().upsert(TrialFileChangeEntity(existing?.id ?: UUID.randomUUID().toString(), entity.targetBranchId, entity.relativePath, type, existing?.baseHash, entity.preHunksJson, now))
                }
                val afterUndo = resolveBranchFileContent(entity.targetBranchId, entity.relativePath)
                val ok = if (entity.preHash != null) afterUndo != null && sha256Hex(afterUndo) == entity.preHash else afterUndo == null
                if (!ok) return@withContext AdoptOutcome(false, message = "分支撤销恢复后哈希校验未通过")
            }
            db.trialAdoptionDao().upsert(entity.copy(status = TrialAdoptionStatuses.UNDONE, undoneAt = System.currentTimeMillis()))
            AdoptOutcome(true, adoptionId = entity.id, message = "已撤销采用，目标内容已逐字节恢复（哈希校验一致）")
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
