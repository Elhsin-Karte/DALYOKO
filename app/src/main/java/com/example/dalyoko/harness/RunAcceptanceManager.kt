package com.example.dalyoko.harness

import androidx.room.withTransaction
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ArtifactDeliveryChannels
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunAcceptanceSpecEntity
import com.example.dalyoko.data.local.RunAcceptanceStatuses
import com.example.dalyoko.data.local.RunArtifactStatuses
import com.example.dalyoko.data.local.RunExpectedArtifactEntity
import com.example.dalyoko.data.local.TrialResultFormats
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.harness.trial.TrialResultVerifier
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

@Serializable
internal data class ArtifactConditionDto(
    val requiredSubstrings: List<String> = emptyList(),
    val minChars: Int = 1,
)

private val conditionJsonCodec = Json { ignoreUnknownKeys = true }

/**
 * Strict decode: corrupt syntax, non-object root, wrong field types or negative minChars throw.
 * Valid JSON objects with omitted schema-default fields (legacy V8 encoding) decode with those defaults.
 */
internal fun decodeAcceptanceConditionStrict(raw: String): ArtifactConditionDto {
    if (raw.isBlank()) throw IllegalArgumentException("验收条件 JSON 为空字符串")
    com.example.dalyoko.data.JsonDepthGuard.ensureWithin(raw)
    val dto = conditionJsonCodec.decodeFromString(ArtifactConditionDto.serializer(), raw)
    require(dto.minChars >= 0) { "验收条件 minChars 不能为负数" }
    return dto
}

internal fun isAcceptanceConditionValid(raw: String): Boolean =
    runCatching { decodeAcceptanceConditionStrict(raw) }.isSuccess

internal fun isRetryableWorkspaceArtifact(item: RunExpectedArtifactEntity): Boolean =
    item.deliveryChannel == ArtifactDeliveryChannels.WORKSPACE_FILE &&
        item.status in setOf(
            RunArtifactStatuses.MISSING,
            RunArtifactStatuses.FORMAT_INVALID,
            RunArtifactStatuses.CONTENT_UNQUALIFIED,
        )

data class ExpectedArtifactSpec(
    val label: String,
    val relativePath: String,
    val format: String = formatForPath(relativePath),
    val requiredSubstrings: List<String> = emptyList(),
    val minChars: Int = 1,
    val deliveryChannel: String = ArtifactDeliveryChannels.WORKSPACE_FILE,
) {
    companion object {
        fun formatForPath(path: String): String = when {
            path.endsWith(".md", true) || path.endsWith(".markdown", true) -> TrialResultFormats.MD
            path.endsWith(".csv", true) -> TrialResultFormats.CSV
            path.endsWith(".pdf", true) -> TrialResultFormats.PDF
            path.endsWith(".docx", true) -> "DOCX"
            path.endsWith(".json", true) -> "JSON"
            else -> TrialResultFormats.TXT
        }
    }
}

data class AcceptanceSummary(
    val spec: RunAcceptanceSpecEntity,
    val items: List<RunExpectedArtifactEntity>,
) {
    val statusLabel: String get() = spec.statusLabel
    val undeliveredItems: List<RunExpectedArtifactEntity> get() = items.filter { it.status != RunArtifactStatuses.DELIVERED }
}

data class MissingRunExecOutcome(
    val runStatus: String,
    val runId: String? = null,
    val error: String? = null,
)

data class MissingRetryOutcome(
    val executed: Boolean,
    val stopped: Boolean,
    val reason: String,
    val summary: AcceptanceSummary,
    val retryRunId: String? = null,
)

/**
 * V8 acceptance and user-triggered missing-item retry.
 * Run execution status lives in agent_runs and is never mutated here; acceptance has its own tables.
 * Local verification reuses TrialResultVerifier and never calls any model.
 */
class RunAcceptanceManager(
    private val db: AppDatabase,
    private val workspaceProvider: (preferDemo: Boolean) -> WorkspaceFiles,
    private val runMissingExecutor: suspend (TurnPlan) -> MissingRunExecOutcome,
    private val currentPermissionModeProvider: (suspend () -> AgentPermissionMode)? = null,
    private val demoModeActiveProvider: (suspend () -> Boolean)? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val retryMutex = Mutex()

    companion object {
        val RETRY_TOOL_WHITELIST: Set<String> = setOf(
            "files_list", "files_read", "files_glob", "files_grep", "files_read_range", "files_write", "files_edit", FileExportTool.TOOL_NAME,
        )
    }

    fun observeSpec(runId: String): Flow<RunAcceptanceSpecEntity?> = db.runAcceptanceDao().observeSpec(runId)
    fun observeItems(runId: String): Flow<List<RunExpectedArtifactEntity>> = db.runAcceptanceDao().observeItems(runId)
    fun observeLatestSpec(conversationId: String): Flow<RunAcceptanceSpecEntity?> =
        db.runAcceptanceDao().observeLatestSpec(conversationId)

    private fun workspaceFor(spec: RunAcceptanceSpecEntity): WorkspaceFiles {
        val customRoot = spec.workspaceRootPath
        if (!customRoot.isNullOrBlank()) return WorkspaceFiles(File(customRoot))
        return workspaceProvider(spec.preferDemo)
    }

    private fun encodeCondition(spec: ExpectedArtifactSpec): String = buildJsonObject {
        put("requiredSubstrings", buildJsonArray {
            spec.requiredSubstrings.filter { it.isNotBlank() }.forEach { add(it) }
        })
        put("minChars", spec.minChars.coerceAtLeast(0))
    }.toString()

    suspend fun declareExpectations(
        runId: String,
        specs: List<ExpectedArtifactSpec>,
        userConfirmed: Boolean = true,
        providerProfileId: String? = null,
        model: String? = null,
        permissionMode: String? = null,
        budgetPoolKey: String? = null,
        inputSeed: String? = null,
        workspaceRootPath: String? = null,
        preferDemo: Boolean = false,
    ): AcceptanceSummary {
        require(userConfirmed) { "预期成果必须经用户确认后才能保存" }
        require(specs.size <= 50) { "单次预期成果数量不能超过 50 项" }
        for (s in specs) {
            require(s.relativePath.isNotBlank()) { "预期成果相对路径不能为空" }
            require(s.deliveryChannel == ArtifactDeliveryChannels.WORKSPACE_FILE || s.deliveryChannel == ArtifactDeliveryChannels.EXTERNAL_APP) {
                "不支持的交付渠道：${s.deliveryChannel}"
            }
        }
        val now = System.currentTimeMillis()
        db.withTransaction {
            val run = db.agentRunDao().get(runId)
            val existingSpec = db.runAcceptanceDao().getSpec(runId)
            val cid = run?.conversationId ?: existingSpec?.conversationId
                ?: throw IllegalArgumentException("未找到运行记录 runId=$runId，预期成果必须关联真实 run")
            val resolvedWorkspaceRoot = workspaceRootPath ?: existingSpec?.workspaceRootPath
            val resolvedProviderId = providerProfileId ?: existingSpec?.providerProfileId
                ?: run?.let { r -> db.messageDao().get(r.userMessageId)?.provider } ?: "deepseek"
            val resolvedModel = model ?: existingSpec?.model ?: run?.modelId ?: "deepseek-flash"
            val resolvedInputSeed = inputSeed ?: existingSpec?.inputSeed
                ?: run?.let { r -> db.messageDao().get(r.userMessageId)?.content } ?: ""
            val runEnvObj = run?.let { r ->
                db.agentRunDao().getSteps(r.id).lastOrNull { it.kind == "RUN_ENV" }?.detail
            }?.let { raw -> runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() }
            val runEnvPerm = runEnvObj?.get("permissionMode")?.jsonPrimitive?.content
                ?.let { raw -> runCatching { AgentPermissionMode.fromStorage(raw) }.getOrNull() }?.storageKey
            val runEnvDemo = runEnvObj?.get("demoMode")?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val runEnvWorkspace = runEnvObj?.get("workspaceRoot")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
            val resolvedWorkspace = resolvedWorkspaceRoot ?: runEnvWorkspace
            val specEntity = RunAcceptanceSpecEntity(
                runId = runId,
                conversationId = cid,
                status = RunAcceptanceStatuses.NO_EXPECTATIONS,
                statusLabel = "核验中",
                expectedCount = specs.size,
                deliveredCount = 0,
                providerProfileId = resolvedProviderId,
                model = resolvedModel,
                permissionMode = permissionMode ?: runEnvPerm ?: existingSpec?.permissionMode ?: AgentPermissionMode.ASK.storageKey,
                budgetPoolKey = budgetPoolKey ?: existingSpec?.budgetPoolKey
                    ?: db.budgetDao().getByRun(runId).firstOrNull()?.poolKey ?: "run:$runId",
                inputSeed = resolvedInputSeed,
                preferDemo = runEnvDemo ?: (if (resolvedWorkspace != null) false else preferDemo || (existingSpec?.preferDemo == true)),
                workspaceRootPath = resolvedWorkspace,
                createdAt = existingSpec?.createdAt ?: now,
                updatedAt = now,
            )
            val oldItems = db.runAcceptanceDao().getItems(runId)
            val oldByKey = oldItems.associateBy { it.relativePath + "|" + it.deliveryChannel }
            db.runAcceptanceDao().deleteItemsForRun(runId)
            val newItems = specs.map { s ->
                val key = s.relativePath + "|" + s.deliveryChannel
                val old = oldByKey[key]
                val conditionJson = encodeCondition(s)
                val itemLabel = s.label.ifBlank { s.relativePath }
                val itemFormat = s.format.uppercase()
                val inputsUnchanged = old != null &&
                    old.conditionJson == conditionJson &&
                    old.format == itemFormat &&
                    old.label == itemLabel &&
                    existingSpec?.inputSeed == resolvedInputSeed &&
                    existingSpec.providerProfileId == resolvedProviderId &&
                    existingSpec.model == resolvedModel
                RunExpectedArtifactEntity(
                    id = old?.id ?: UUID.randomUUID().toString(),
                    runId = runId,
                    label = itemLabel,
                    relativePath = s.relativePath,
                    format = itemFormat,
                    conditionJson = conditionJson,
                    deliveryChannel = s.deliveryChannel,
                    status = "PENDING_CHECK",
                    detail = "待本地核验",
                    // Bug 32: preserve recorded hash & confirmation on unchanged inputs so PDF manual confirm is not wiped.
                    actualSha256 = if (inputsUnchanged && old != null) old.actualSha256 else null,
                    actualSizeBytes = if (inputsUnchanged && old != null) old.actualSizeBytes else 0L,
                    // Preserve failure streak only when item-specific inputs are unchanged; changed inputs reset.
                    consecutiveFailures = if (inputsUnchanged && old != null) old.consecutiveFailures else 0,
                    lastAttemptFingerprint = if (inputsUnchanged && old != null) old.lastAttemptFingerprint else null,
                    externalOpenedAt = old?.externalOpenedAt,
                    userConfirmedAt = when {
                        old == null -> null
                        s.deliveryChannel == ArtifactDeliveryChannels.WORKSPACE_FILE && !inputsUnchanged -> null
                        else -> old.userConfirmedAt
                    },
                    evidenceJson = "[]",
                    updatedAt = now,
                )
            }
            db.runAcceptanceDao().upsertSpec(specEntity)
            db.runAcceptanceDao().upsertItems(newItems)
        }
        return verifyRun(runId)
    }

    /** Bug 11 fix: insert ONLY the new external item without rebuilding/overwriting any existing item's condition or history. */
    suspend fun addExternalItem(
        runId: String,
        relativePath: String,
        label: String? = null,
        format: String? = null,
    ): AcceptanceSummary {
        val rel = relativePath.trim()
        require(rel.isNotBlank()) { "外部交付路径不能为空" }
        db.withTransaction {
            val spec = db.runAcceptanceDao().getSpec(runId)
                ?: throw IllegalArgumentException("运行 $runId 未声明预期成果")
            val items = db.runAcceptanceDao().getItems(runId)
            require(items.size < 50) { "预期成果数量不能超过 50 项" }
            require(items.none { it.relativePath == rel && it.deliveryChannel == ArtifactDeliveryChannels.EXTERNAL_APP }) {
                "该外部路径已在预期清单中：$rel"
            }
            val now = System.currentTimeMillis()
            val itemLabel = label?.takeIf { it.isNotBlank() } ?: rel.substringAfterLast('/').ifBlank { rel }
            val itemFormat = (format ?: ExpectedArtifactSpec.formatForPath(rel)).uppercase()
            val row = RunExpectedArtifactEntity(
                id = UUID.randomUUID().toString(),
                runId = runId,
                label = itemLabel,
                relativePath = rel,
                format = itemFormat,
                conditionJson = encodeCondition(
                    ExpectedArtifactSpec(itemLabel, rel, itemFormat, deliveryChannel = ArtifactDeliveryChannels.EXTERNAL_APP),
                ),
                deliveryChannel = ArtifactDeliveryChannels.EXTERNAL_APP,
                status = RunArtifactStatuses.PENDING_USER_CONFIRM,
                detail = "外部应用交付待打开编辑页并由用户确认",
                actualSha256 = null,
                actualSizeBytes = 0L,
                consecutiveFailures = 0,
                lastAttemptFingerprint = null,
                externalOpenedAt = null,
                userConfirmedAt = null,
                evidenceJson = "[]",
                updatedAt = now,
            )
            // Insert ONLY this single row; existing rows' conditionJson/failure counters/fingerprints remain untouched.
            db.runAcceptanceDao().upsertItems(listOf(row))
            db.runAcceptanceDao().upsertSpec(spec.copy(expectedCount = items.size + 1, updatedAt = now))
        }
        return verifyRun(runId)
    }

    suspend fun verifyRun(runId: String): AcceptanceSummary = withContext(Dispatchers.IO) {
        val spec = db.runAcceptanceDao().getSpec(runId)
            ?: throw IllegalArgumentException("运行 $runId 未声明预期成果")
        val currentItems = db.runAcceptanceDao().getItems(runId)
        val ws = runCatching { workspaceFor(spec) }.getOrNull()
        val now = System.currentTimeMillis()

        val snapshotById = currentItems.associateBy { it.id }
        val evaluatedById = currentItems.associate { it.id to evaluateItem(it, spec, ws, now) }

        // Bug 22 fix: optimistic CAS inside write transaction — re-read current DB rows, never overwrite concurrent
        // condition edits/new items, never resurrect deleted rows, and compute spec summary from actual final rows.
        val committed = db.withTransaction {
            val freshSpec = db.runAcceptanceDao().getSpec(runId)
                ?: throw IllegalStateException("核验期间验收规范已被删除，已放弃过期写入")
            val freshItems = db.runAcceptanceDao().getItems(runId)
            val finalRows = freshItems.map { fresh ->
                val orig = snapshotById[fresh.id]
                val ev = evaluatedById[fresh.id]
                if (orig == null || ev == null || !sameEvaluationInputs(fresh, orig)) {
                    evaluateItem(fresh, freshSpec, ws, now)
                } else {
                    ev.copy(
                        consecutiveFailures = fresh.consecutiveFailures,
                        lastAttemptFingerprint = fresh.lastAttemptFingerprint,
                    )
                }
            }
            val pair = computeSummaryState(finalRows)
            val newSpec = freshSpec.copy(
                status = pair.first, statusLabel = pair.second,
                expectedCount = finalRows.size,
                deliveredCount = finalRows.count { it.status == RunArtifactStatuses.DELIVERED },
                updatedAt = System.currentTimeMillis(),
            )
            if (finalRows.isNotEmpty()) db.runAcceptanceDao().upsertItems(finalRows)
            db.runAcceptanceDao().upsertSpec(newSpec)
            newSpec to finalRows
        }
        AcceptanceSummary(committed.first, committed.second)
    }

    private fun sameEvaluationInputs(a: RunExpectedArtifactEntity, b: RunExpectedArtifactEntity): Boolean =
        a.conditionJson == b.conditionJson &&
            a.relativePath == b.relativePath &&
            a.format == b.format &&
            a.label == b.label &&
            a.deliveryChannel == b.deliveryChannel &&
            a.userConfirmedAt == b.userConfirmedAt &&
            a.externalOpenedAt == b.externalOpenedAt

    private fun computeSummaryState(items: List<RunExpectedArtifactEntity>): Pair<String, String> {
        val total = items.size
        val delivered = items.count { it.status == RunArtifactStatuses.DELIVERED }
        val pendingConfirm = items.count {
            it.status == RunArtifactStatuses.PENDING_USER_CONFIRM || it.status == RunArtifactStatuses.CONTENT_UNVERIFIED
        }
        return when {
            total == 0 -> RunAcceptanceStatuses.NO_EXPECTATIONS to "未声明预期成果"
            delivered == total -> RunAcceptanceStatuses.VERIFIED_ALL to "全部达标 · $delivered/$total"
            delivered > 0 -> RunAcceptanceStatuses.PARTIAL to "部分完成 · $delivered/$total"
            pendingConfirm > 0 -> RunAcceptanceStatuses.PENDING_USER_CONFIRM to "待用户确认 · 0/$total"
            else -> RunAcceptanceStatuses.NOT_DELIVERED to "未交付 · 0/$total"
        }
    }

    private fun evidenceJson(item: RunExpectedArtifactEntity, detail: String, viewedSha: String? = viewedShaOf(item)): String =
        buildJsonArray {
            add(buildJsonObject {
                put("label", "打开证据文件")
                put("kind", "workspace_file")
                put("path", item.relativePath)
            })
            add(buildJsonObject {
                put("label", "来源运行")
                put("kind", "run")
                put("runId", item.runId)
                put("detail", detail.take(160))
            })
            if (viewedSha != null) {
                add(buildJsonObject {
                    put("kind", "viewed_pdf_sha256")
                    put("sha256", viewedSha)
                    put("label", "用户最近查看的 PDF 版本哈希")
                })
            }
        }.toString()

    private fun viewedShaOf(item: RunExpectedArtifactEntity): String? = runCatching {
        com.example.dalyoko.data.JsonDepthGuard.ensureWithin(item.evidenceJson)
        val arr = Json.parseToJsonElement(item.evidenceJson).jsonArray
        for (el in arr) {
            val obj = el as? kotlinx.serialization.json.JsonObject ?: continue
            val kind = (obj["kind"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (kind == "viewed_pdf_sha256") {
                val sha = (obj["sha256"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                if (!sha.isNullOrBlank()) return@runCatching sha
            }
        }
        null
    }.getOrNull()

    private fun jsonStr(s: String): String = kotlinx.serialization.json.JsonPrimitive(s).toString()

    /** Bug 30: record exact file SHA-256 at the moment user taps open/open-with, persisted in evidenceJson metadata. */
    suspend fun recordWorkspaceContentViewed(itemId: String): String? {
        val sha = db.withTransaction {
            val item = db.runAcceptanceDao().getItem(itemId) ?: return@withTransaction null
            if (item.deliveryChannel != ArtifactDeliveryChannels.WORKSPACE_FILE) return@withTransaction null
            val spec = db.runAcceptanceDao().getSpec(item.runId) ?: return@withTransaction null
            val ws = runCatching { workspaceFor(spec) }.getOrNull() ?: return@withTransaction null
            val file = runCatching { ws.resolve(item.relativePath) }.getOrNull()
            val curSha = if (file != null && file.isFile) sha256File(file) else null
            if (curSha != null) {
                db.runAcceptanceDao().updateItem(
                    item.copy(
                        actualSha256 = curSha,
                        actualSizeBytes = file?.length() ?: 0L,
                        evidenceJson = evidenceJson(item, item.detail, viewedSha = curSha),
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
            curSha
        }
        return sha
    }

    private fun sha256File(file: File): String? = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }.getOrNull()

    private fun evaluateItem(
        item: RunExpectedArtifactEntity,
        spec: RunAcceptanceSpecEntity,
        ws: WorkspaceFiles?,
        now: Long,
    ): RunExpectedArtifactEntity {
        // Bug 13: corrupt/invalid condition is explicitly marked and never downgraded to default empty conditions.
        val cond = try {
            decodeAcceptanceConditionStrict(item.conditionJson)
        } catch (_: Exception) {
            null
        }
        if (cond == null) {
            val detail = "验收条件 JSON 损坏或字段非法，已标记 INVALID_CONDITION（禁止自动通过验收及自动构建补缺）"
            return item.copy(
                status = RunArtifactStatuses.INVALID_CONDITION,
                detail = detail,
                evidenceJson = evidenceJson(item, detail),
                updatedAt = now,
            )
        }

        if (item.deliveryChannel == ArtifactDeliveryChannels.EXTERNAL_APP) {
            val confirmed = item.userConfirmedAt != null
            val detail = when {
                confirmed -> "用户已确认外部应用交付"
                item.externalOpenedAt != null -> "外部应用编辑页已打开，待用户确认交付（不会自动判为已交付）"
                else -> "外部应用交付待打开编辑页并由用户确认"
            }
            val targetFile = ws?.let { w -> runCatching { w.resolve(item.relativePath) }.getOrNull() }
            val sha = if (confirmed && targetFile != null && targetFile.isFile) sha256File(targetFile) else item.actualSha256
            return item.copy(
                status = if (confirmed) RunArtifactStatuses.DELIVERED else RunArtifactStatuses.PENDING_USER_CONFIRM,
                detail = detail,
                actualSha256 = sha,
                actualSizeBytes = if (targetFile != null && targetFile.isFile) targetFile.length() else item.actualSizeBytes,
                evidenceJson = evidenceJson(item, detail),
                updatedAt = now,
            )
        }

        val file: File? = ws?.let { w -> runCatching { w.resolve(item.relativePath) }.getOrNull() }
        if (ws == null || file == null) {
            val detail = "工作区不可用或路径非法/超出沙盒：${item.relativePath.take(120)}"
            return item.copy(
                status = RunArtifactStatuses.MISSING, detail = detail,
                actualSha256 = null, actualSizeBytes = 0L, evidenceJson = evidenceJson(item, detail), updatedAt = now,
            )
        }
        val check = runCatching { TrialResultVerifier.checkFile(file, item.format) }.getOrNull()
            ?: TrialResultVerifier.CheckOutcome(false, false, false, "文件检查异常")

        val detail: String
        val status: String
        var outUserConfirmedAt: Long? = item.userConfirmedAt
        val currentSha = if (check.exists && check.readable) sha256File(file) else null
        if (!check.exists || !check.readable) {
            status = RunArtifactStatuses.MISSING
            detail = check.detail
        } else if (!check.formatValid) {
            status = RunArtifactStatuses.FORMAT_INVALID
            detail = check.detail
        } else {
            val isPdf = item.format.equals("PDF", ignoreCase = true)
            if (isPdf) {
                // Bug 12: PDF body text cannot be reliably verified locally yet — never auto-pass content requirements.
                // Only explicit user confirmation bound to the exact file SHA-256 marks DELIVERED; byte changes invalidate it.
                val confirmedHashMatches = item.userConfirmedAt != null && item.actualSha256 != null && item.actualSha256 == currentSha
                if (confirmedHashMatches) {
                    status = RunArtifactStatuses.DELIVERED
                    detail = "${check.detail}；用户已人工核对正文并确认满足要求（sha256=${currentSha?.take(12) ?: "-"}）"
                } else {
                    outUserConfirmedAt = null
                    status = RunArtifactStatuses.CONTENT_UNVERIFIED
                    detail = buildString {
                        append(check.detail)
                        append("；格式与页面检查通过，尚未验证正文是否满足关键词要求（关键词：")
                        append(cond.requiredSubstrings.joinToString("、").ifBlank { "未指定" })
                        append("，最少字符 ${cond.minChars}），请打开文件人工确认后点击「确认内容达标」")
                    }
                }
            } else {
                var failReason: String? = null
                val isDocx = item.format.equals("DOCX", ignoreCase = true)
                val bytes = if (file.length() > 4L * 1024 * 1024) null else runCatching { file.readBytes() }.getOrNull()
                if (bytes == null) {
                    failReason = "内容读取失败或超过内容核验上限"
                } else {
                    val text = if (isDocx) {
                        runCatching { com.example.dalyoko.data.document.DocxCodec.readToMarkdown(java.io.ByteArrayInputStream(bytes)) }.getOrElse {
                            failReason = "DOCX 正文解析失败：${it.message?.take(60)}"
                            null
                        }
                    } else String(bytes, Charsets.UTF_8)
                    if (text != null) {
                        val missing = cond.requiredSubstrings.filter { !text.contains(it) }
                        when {
                            missing.isNotEmpty() -> failReason = "内容条件未达标：缺少关键词 ${missing.joinToString("、") { it.take(40) }}"
                            text.length < cond.minChars -> failReason = "内容条件未达标：正文长度 ${text.length} 少于要求的最少字符 ${cond.minChars}"
                        }
                    }
                }
                if (failReason != null) {
                    status = RunArtifactStatuses.CONTENT_UNQUALIFIED
                    detail = failReason
                } else {
                    status = RunArtifactStatuses.DELIVERED
                    detail = "${check.detail}；内容条件通过"
                }
            }
        }
        val size = if (check.exists) file.length() else 0L
        return item.copy(
            status = status, detail = detail, actualSha256 = currentSha, actualSizeBytes = size,
            userConfirmedAt = outUserConfirmedAt, evidenceJson = evidenceJson(item, detail), updatedAt = now,
        )
    }

    suspend fun markExternalPageOpened(itemId: String): AcceptanceSummary {
        db.withTransaction {
            val item = db.runAcceptanceDao().getItem(itemId) ?: throw IllegalArgumentException("预期成果项不存在：$itemId")
            require(item.deliveryChannel == ArtifactDeliveryChannels.EXTERNAL_APP) { "仅外部应用交付项支持标记外部编辑页" }
            val now = System.currentTimeMillis()
            db.runAcceptanceDao().updateItem(
                item.copy(
                    externalOpenedAt = now,
                    status = if (item.userConfirmedAt != null) item.status else RunArtifactStatuses.PENDING_USER_CONFIRM,
                    detail = if (item.userConfirmedAt != null) item.detail else "外部应用编辑页已打开，待用户确认交付",
                    updatedAt = now,
                ),
            )
        }
        val item = db.runAcceptanceDao().getItem(itemId)!!
        return verifyRun(item.runId)
    }

    suspend fun confirmExternalItem(itemId: String, confirmed: Boolean): AcceptanceSummary {
        val runId = db.withTransaction {
            val item = db.runAcceptanceDao().getItem(itemId) ?: throw IllegalArgumentException("预期成果项不存在：$itemId")
            require(item.deliveryChannel == ArtifactDeliveryChannels.EXTERNAL_APP) { "仅外部应用交付项支持外部交付确认" }
            val now = System.currentTimeMillis()
            db.runAcceptanceDao().updateItem(
                item.copy(
                    userConfirmedAt = if (confirmed) now else null,
                    status = if (confirmed) RunArtifactStatuses.DELIVERED else RunArtifactStatuses.PENDING_USER_CONFIRM,
                    updatedAt = now,
                ),
            )
            item.runId
        }
        return verifyRun(runId)
    }

    /** Bug 12 + Bug 30: manual PDF body confirmation bound to the VIEWED version hash, never blindly reading new hash. */
    suspend fun confirmWorkspaceContentItem(itemId: String, confirmed: Boolean): AcceptanceSummary {
        var rejectMessage: String? = null
        val runId = db.withTransaction {
            val item = db.runAcceptanceDao().getItem(itemId) ?: throw IllegalArgumentException("预期成果项不存在：$itemId")
            require(item.deliveryChannel == ArtifactDeliveryChannels.WORKSPACE_FILE && item.format.equals("PDF", true)) {
                "仅工作区 PDF 文件支持正文人工核对确认"
            }
            val spec = db.runAcceptanceDao().getSpec(item.runId) ?: throw IllegalArgumentException("未找到验收规范")
            val ws = workspaceFor(spec)
            val now = System.currentTimeMillis()
            if (!confirmed) {
                db.runAcceptanceDao().updateItem(item.copy(userConfirmedAt = null, updatedAt = now))
                return@withTransaction item.runId
            }
            val file = runCatching { ws.resolve(item.relativePath) }.getOrNull()
            val currentSha = if (file != null && file.isFile) sha256File(file) else null
            val viewedSha = viewedShaOf(item) ?: item.actualSha256
            when {
                currentSha == null -> {
                    rejectMessage = "PDF 文件当前不可读取，无法确认内容达标"
                }
                viewedSha == null -> {
                    rejectMessage = "尚未记录你查看的 PDF 版本，请先点击「打开证据」或「打开方式」阅读当前版本后再确认"
                }
                viewedSha != currentSha -> {
                    db.runAcceptanceDao().updateItem(
                        item.copy(
                            detail = "PDF 版本已在查看后变化（当前 sha256=${currentSha.take(12)}），请重新打开最新文件阅读后再确认",
                            actualSha256 = currentSha,
                            evidenceJson = evidenceJson(item, item.detail, viewedSha = null),
                            updatedAt = now,
                        ),
                    )
                    rejectMessage = "PDF 文件在你查看后已被替换（版本哈希不一致），已拒绝确认未阅读的新版本，请重新打开最新文件阅读后再确认"
                }
                else -> {
                    db.runAcceptanceDao().updateItem(
                        item.copy(
                            userConfirmedAt = now, actualSha256 = currentSha,
                            actualSizeBytes = file!!.length(),
                            evidenceJson = evidenceJson(item, item.detail, viewedSha = viewedSha),
                            updatedAt = now,
                        ),
                    )
                }
            }
            item.runId
        }
        val summary = verifyRun(runId)
        rejectMessage?.let { throw IllegalStateException(it) }
        return summary
    }

    suspend fun retryMissingItems(runId: String, userTriggered: Boolean = true): MissingRetryOutcome {
        require(userTriggered) { "只补缺失项只能由用户显式触发，不允许自动重跑" }
        return retryMutex.withLock { retryMissingLocked(runId) }
    }

    private suspend fun retryMissingLocked(runId: String): MissingRetryOutcome {
        val before = verifyRun(runId)
        val spec = before.spec
        // Only genuine local file failures are model-retryable; PDF pending human verification and INVALID_CONDITION never auto-run.
        val missingWorkspace = before.items.filter { isRetryableWorkspaceArtifact(it) }
        if (missingWorkspace.isEmpty()) {
            return MissingRetryOutcome(
                executed = false, stopped = false,
                reason = "当前没有可由补缺补齐的缺失工作区文件（外部应用项需用户确认交付，PDF 待人工核对正文或条件损坏项需人工处理，或无缺失项）",
                summary = before,
            )
        }

        // Bug 19: per-item fingerprint so adding/removing unrelated items never resets another item's failure streak.
        val fpById = missingWorkspace.associate { it.id to computeItemFingerprint(spec, it) }
        val eligible = missingWorkspace.filterNot {
            it.consecutiveFailures >= 2 && it.lastAttemptFingerprint == fpById[it.id]
        }
        if (eligible.isEmpty()) {
            val labels = missingWorkspace.joinToString("、") { it.label }
            return MissingRetryOutcome(
                executed = false, stopped = true,
                reason = "已停止补缺：相同参数连续两次失败且输入未变（$labels）。请修改预期要求或补充资料后再试，不会继续扣费重试",
                summary = before,
            )
        }

        val ws = runCatching { workspaceFor(spec) }.getOrNull()
        val allowPaths = eligible.mapNotNull { item -> ws?.let { w -> runCatching { w.canonicalRelativePath(item.relativePath) }.getOrNull() } }.toSet()
        if (allowPaths.isEmpty()) {
            return MissingRetryOutcome(false, true, "缺失项路径超出工作区沙盒，已拒绝补缺", before)
        }

        val itemPromptLines = buildString {
            append("只创建或修正下面列出的未交付文件，严禁修改任何其它文件（已交付文件禁止改动）。\n")
            eligible.forEachIndexed { idx, item ->
                val cond = try {
                    decodeAcceptanceConditionStrict(item.conditionJson)
                } catch (e: Exception) {
                    return MissingRetryOutcome(false, true, "验收条件损坏，已拒绝构建补缺提示词：${item.label}", before)
                }
                append(idx + 1).append(". 相对路径：").append(item.relativePath)
                    .append(" ｜名称：").append(item.label)
                    .append(" ｜格式：").append(item.format)
                    .append(" ｜必须包含关键词：").append(cond.requiredSubstrings.joinToString("、"))
                    .append(" ｜最少字符：").append(cond.minChars)
                    .append(" ｜上次未达标原因：").append(item.detail.take(140)).append('\n')
            }
            append("写完后用一句话简述补齐结果。")
        }

        val activeDemoNow = demoModeActiveProvider?.invoke()
        if (activeDemoNow != null && activeDemoNow != spec.preferDemo) {
            return MissingRetryOutcome(
                executed = false, stopped = false,
                reason = "当前运行环境与原任务环境不一致（原任务为${if (spec.preferDemo) "离线演示" else "真实接口"}环境），已暂停补缺且未发起模型请求（连续失败计数不变）；请恢复原环境或重新确认后再补缺",
                summary = before,
            )
        }
        val originalMode = AgentPermissionMode.fromStorage(spec.permissionMode)
        val globalMode = currentPermissionModeProvider?.invoke()
        val modeEnum = if (globalMode != null) ExecutionPolicy.minMode(originalMode, globalMode) else originalMode
        if (modeEnum == AgentPermissionMode.CHAT || modeEnum == AgentPermissionMode.PLAN) {
            return MissingRetryOutcome(
                executed = false, stopped = false,
                reason = "补缺需要文件写入工具权限，原授权与当前授权的交集为「${modeEnum.label}」，未发起模型请求（连续失败计数不变）；请将权限切至逐次审批或自动编辑后重试",
                summary = before,
            )
        }
        val conv = db.conversationDao().get(spec.conversationId)
            ?: return MissingRetryOutcome(false, true, "原会话已不存在，未启动补缺", before)

        // Bug 24: anchor context strictly to ORIGINAL run's branch (spec.runId -> agent_runs.userMessageId -> run result node),
        // never to conversation.currentLeafId (user may currently be browsing a different private branch).
        val origRun = db.agentRunDao().get(spec.runId)
            ?: return MissingRetryOutcome(false, true, "原任务运行记录已不存在，无法锚定原分支上下文，已暂停补缺，请重新选择任务", before)
        val origUser = db.messageDao().get(origRun.userMessageId)?.takeIf { it.conversationId == spec.conversationId }
            ?: return MissingRetryOutcome(false, true, "原任务的原始提问消息已删除，无法恢复原分支上下文，已暂停补缺", before)
        val allRows = db.messageDao().getByConversation(spec.conversationId)
        val allFiles = db.attachmentDao().getByConversation(spec.conversationId)
        val runMsgs = allRows.filter { it.runId == origRun.id }
        val anchorNodeId = runMsgs.lastOrNull()?.id ?: origUser.id
        val contextNodes = reconstructPath(allRows, anchorNodeId)
        if (contextNodes.isEmpty() || contextNodes.last().id != anchorNodeId) {
            return MissingRetryOutcome(false, true, "原任务分支上下文链已断裂，已暂停补缺", before)
        }
        val promptText = buildString {
            append("【用户触发补缺：只补未通过验收的缺失文件】\n")
            if (spec.inputSeed.isNotBlank()) {
                append("原始任务要求：").append(spec.inputSeed.take(20_000)).append('\n')
            }
            append(itemPromptLines)
        }
        val promptMsg = MessageEntity(
            id = newId(), conversationId = spec.conversationId, parentId = anchorNodeId,
            role = MessageRoles.USER, content = promptText,
            provider = spec.providerProfileId, model = spec.model, createdAt = System.currentTimeMillis(), status = "COMPLETED",
        )
        val plan = TurnPlan(
            conversationId = spec.conversationId,
            expectedLeaf = anchorNodeId,
            isNew = false,
            preferredModel = spec.model,
            thinking = "off",
            taskMode = modeEnum != AgentPermissionMode.CHAT,
            path = contextNodes + listOf(promptMsg),
            // Only original task message's attachments (never current branch B's attachments).
            files = allFiles.filter { it.messageId == origUser.id },
            insertUser = true,
            permissionMode = modeEnum,
            providerProfileId = spec.providerProfileId,
            budgetPoolKey = spec.budgetPoolKey,
            customWorkspaceRoot = spec.workspaceRootPath,
            toolWhitelist = RETRY_TOOL_WHITELIST,
            writePathAllowlist = allowPaths,
            expectedDemoMode = spec.preferDemo,
            preserveBrowserLeaf = true,
            permissionCeiling = originalMode,
        )
        if (plan.tooLarge) {
            return MissingRetryOutcome(false, true, "补缺上下文超出单次请求预算上限，未启动模型调用", before)
        }

        val execOutcome = try {
            runMissingExecutor(plan)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            MissingRunExecOutcome("FAILED", error = e.message ?: "补缺执行异常")
        }

        // Bug 27: runs that never actually started / budget-blocked before model call / cancelled by user never increment failure streak.
        if (execOutcome.runStatus in setOf("START_REJECTED", "BUDGET_BLOCKED", "CANCELLED")) {
            val refreshed = verifyRun(runId)
            val reasonText = when (execOutcome.runStatus) {
                "START_REJECTED" -> "补缺未启动（${execOutcome.error ?: "会话正忙或运行环境不匹配"}），未发起模型请求，连续失败计数保持不变"
                "BUDGET_BLOCKED" -> "补缺因预算限制未发起模型请求（${execOutcome.error ?: "预算不足"}），未计入执行失败次数，请追加预算后再试"
                else -> "补缺已取消（${execOutcome.error ?: "用户取消或运行中断"}），未计入连续失败次数"
            }
            return MissingRetryOutcome(
                executed = false, stopped = false, reason = reasonText,
                summary = refreshed, retryRunId = execOutcome.runId,
            )
        }

        return withContext(NonCancellable) {
            verifyRun(runId)
            val beforeById = before.items.associateBy { it.id }
            val eligibleIds = eligible.map { it.id }.toSet()
            val now = System.currentTimeMillis()

            val committed = db.withTransaction {
                val freshSpecRow = db.runAcceptanceDao().getSpec(runId) ?: spec
                val freshNowRows = db.runAcceptanceDao().getItems(runId)
                val finalRows = freshNowRows.map { freshNow ->
                    if (freshNow.id !in eligibleIds) return@map freshNow
                    val beforeItem = beforeById[freshNow.id] ?: return@map freshNow
                    // User edited condition/path/format while model was running: never stamp stale failure metadata onto new condition.
                    if (freshNow.conditionJson != beforeItem.conditionJson ||
                        freshNow.relativePath != beforeItem.relativePath ||
                        freshNow.format != beforeItem.format
                    ) {
                        return@map freshNow
                    }
                    val fp = fpById[freshNow.id] ?: return@map freshNow
                    if (freshNow.status == RunArtifactStatuses.DELIVERED) {
                        freshNow.copy(consecutiveFailures = 0, lastAttemptFingerprint = fp, updatedAt = now)
                    } else {
                        val prev = beforeById[freshNow.id]
                        val nextCount = if (prev != null && prev.lastAttemptFingerprint == fp) (prev.consecutiveFailures + 1) else 1
                        val extra = if (nextCount >= 2) "；相同参数连续两次失败且输入未变，已停止继续补缺" else ""
                        freshNow.copy(
                            consecutiveFailures = nextCount,
                            lastAttemptFingerprint = fp,
                            detail = (freshNow.detail.removeSuffix("；相同参数连续两次失败且输入未变，已停止继续补缺") + extra),
                            updatedAt = now,
                        )
                    }
                }
                val pair = computeSummaryState(finalRows)
                val newSpec = freshSpecRow.copy(
                    status = pair.first, statusLabel = pair.second,
                    expectedCount = finalRows.size,
                    deliveredCount = finalRows.count { it.status == RunArtifactStatuses.DELIVERED },
                    updatedAt = now,
                )
                db.runAcceptanceDao().upsertItems(finalRows)
                db.runAcceptanceDao().upsertSpec(newSpec)
                newSpec to finalRows
            }
            val newSpec = committed.first
            val updatedItems = committed.second
            val finalSummary = AcceptanceSummary(newSpec, updatedItems)
            val attemptedNowFailing = updatedItems.filter { it.id in eligibleIds && it.status != RunArtifactStatuses.DELIVERED }
            val stoppedNow = attemptedNowFailing.any { it.consecutiveFailures >= 2 }
            val reason = when {
                attemptedNowFailing.isEmpty() -> "缺失项已全部补齐并通过本地验收（${finalSummary.statusLabel}）"
                stoppedNow -> "部分缺失项相同参数连续两次失败且输入未变，已停止继续补缺：" + attemptedNowFailing.filter { it.consecutiveFailures >= 2 }.joinToString("、") { it.label }
                else -> "本轮补缺结束，本地核验结果：${finalSummary.statusLabel}（未达标：${attemptedNowFailing.joinToString("、") { it.label }}）"
            }
            MissingRetryOutcome(
                executed = true, stopped = stoppedNow, reason = reason,
                summary = finalSummary, retryRunId = execOutcome.runId,
            )
        }
    }

    private fun computeItemFingerprint(spec: RunAcceptanceSpecEntity, item: RunExpectedArtifactEntity): String {
        val raw = buildString {
            append(spec.providerProfileId).append('|').append(spec.model).append('|').append(spec.permissionMode).append('\n')
            append("inputSeed:").append(spec.inputSeed).append('\n')
            append("item:").append(item.relativePath).append('|').append(item.format)
                .append('|').append(item.label).append('|').append(item.conditionJson).append('\n')
        }
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
