package com.example.dalyoko.harness

import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderBaseUrlValidator
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.QueuedSendEntity
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.SendSnapshotEntity
import com.example.dalyoko.data.local.decodeToolCalls
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Application-level persisted queue scheduler (C01–C04).
 * - Chain anchor for the next auto-drained QUEUED item is resolved against the latest naturally COMPLETED run.
 * - Queue row and ADMITTED snapshot are only released after run state confirms `saved == true` (commit persisted).
 * - Pre-commit failure or process restart restores the queue row at its original position and marks snapshot PAUSED (never auto-resends).
 * - Coordinator lookups always use conversationId; stop uses exact run handle via stopIfCurrent when available.
 */
private val MANUAL_SENDABLE_STATUSES = setOf(
    SendSnapshotStatuses.QUEUED,
    SendSnapshotStatuses.PAUSED,
    SendSnapshotStatuses.PREPARED,
)

data class ManualSnapshotDiffItem(
    val field: String,
    val label: String,
    val before: String,
    val after: String,
    val beforeFingerprint: String? = null,
    val afterFingerprint: String? = null,
)

data class ManualSnapshotDiffReview(
    val reviewId: String,
    val snapshotId: String,
    val conversationId: String,
    val diffs: List<ManualSnapshotDiffItem>,
    val draftPreview: String,
    val model: String,
    val providerLabel: String,
    val createdAt: Long,
)

class ChatQueueDrainer(
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val defaultCoordinatorProvider: () -> TaskCoordinator = { container.taskCoordinator },
) {
    private val db get() = container.database
    private val snapshotManager get() = container.sendSnapshotManager
    private val convMutexes = ConcurrentHashMap<String, Mutex>()
    private val watchers = ConcurrentHashMap<String, Job>()
    private val started = AtomicBoolean(false)
    private val _pendingManualDiffReview = MutableStateFlow<ManualSnapshotDiffReview?>(null)
    val pendingManualDiffReview: StateFlow<ManualSnapshotDiffReview?> = _pendingManualDiffReview.asStateFlow()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            container.recovered.await()
            runCatching { recoverOrphanAdmittedSnapshots() }
            launch {
                db.queuedSendDao().observeAllQueueRows()
                    .distinctUntilChanged()
                    .collect { rows -> rows.map { it.conversationId }.distinct().forEach { cid -> kick(cid, defaultCoordinatorProvider()) } }
            }
            launch {
                var prevRunning = emptySet<String>()
                defaultCoordinatorProvider().tasks.collect { map ->
                    val nowRunning = map.filterValues { it.running }.keys
                    val finished = prevRunning - nowRunning
                    for (cid in finished) {
                        val outcome = map[cid]?.outcome
                        if (outcome == RunStatuses.COMPLETED) {
                            kick(cid, defaultCoordinatorProvider())
                        } else if (outcome != null) {
                            runCatching { snapshotManager.pauseQueuedForConversation(cid, "前一轮未自然完成（$outcome），队列已暂停") }
                        }
                    }
                    prevRunning = nowRunning
                }
            }
        }
    }

    fun kick(conversationId: String, coordinator: TaskCoordinator = defaultCoordinatorProvider()) {
        scope.launch { drain(conversationId, coordinator) }
    }

    suspend fun drain(conversationId: String, coordinator: TaskCoordinator): Boolean {
        val mutex = convMutexes.getOrPut(conversationId) { Mutex() }
        return mutex.withLock {
            withContext(Dispatchers.IO) { drainNextLocked(conversationId, coordinator) }
        }
    }

    suspend fun drainNextLocked(conversationId: String, coordinator: TaskCoordinator): Boolean {
        if (coordinator.busy(conversationId)) return false
        while (true) {
            val qRow = db.queuedSendDao().getByConversation(conversationId).firstOrNull() ?: return false
            val snap = db.sendSnapshotDao().get(qRow.snapshotId)
            if (snap == null || snap.status == com.example.dalyoko.harness.SendSnapshotStatuses.CONSUMED || snap.status == com.example.dalyoko.harness.SendSnapshotStatuses.CANCELLED) {
                db.queuedSendDao().delete(qRow.id)
                continue
            }
            if (snap.status != com.example.dalyoko.harness.SendSnapshotStatuses.QUEUED) return false
            if (coordinator.busy(conversationId)) return false
            return startAutoSnapshotInternal(conversationId, snap, coordinator, qRow)
        }
    }

    /**
     * N72/N73 manual send: validate candidate & surface environment diffs BEFORE overwriting snapshot
     * or stopping any currently running task. Confirmed diffs are executed via confirmManualSnapshotDiffAndSend.
     */
    suspend fun sendSnapshotNow(snapshotId: String, coordinator: TaskCoordinator): Boolean =
        sendManualInternal(snapshotId, coordinator, confirmedReviewId = null, useOriginalBranch = true)

    suspend fun confirmManualSnapshotDiffAndSend(
        coordinator: TaskCoordinator,
        expectedConversationId: String? = null,
        expectedReviewId: String? = null,
        useOriginalBranch: Boolean = true,
    ): Boolean {
        val review = _pendingManualDiffReview.value ?: return false
        if (expectedConversationId != null && review.conversationId != expectedConversationId) return false
        if (expectedReviewId != null && review.reviewId != expectedReviewId) return false
        return sendManualInternal(review.snapshotId, coordinator, confirmedReviewId = review.reviewId, useOriginalBranch = useOriginalBranch)
    }

    fun cancelManualSnapshotDiff() {
        _pendingManualDiffReview.value = null
    }

    private suspend fun sendManualInternal(
        snapshotId: String,
        coordinator: TaskCoordinator,
        confirmedReviewId: String?,
        useOriginalBranch: Boolean = true,
    ): Boolean {
        val initial = db.sendSnapshotDao().get(snapshotId) ?: return false
        if (initial.status !in MANUAL_SENDABLE_STATUSES) return false
        val conversationId = initial.conversationId
        val mutex = convMutexes.getOrPut(conversationId) { Mutex() }
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val snap = db.sendSnapshotDao().get(snapshotId) ?: return@withContext false
                if (snap.status !in MANUAL_SENDABLE_STATUSES) return@withContext false

                val hardError = manualHardPrecheckError(snap)
                if (hardError != null) {
                    snapshotManager.markPaused(snap.id, hardError)
                    return@withContext false
                }

                val currentDiffs = computeManualEnvironmentDiffs(snap)
                if (confirmedReviewId == null) {
                    if (currentDiffs.isNotEmpty()) {
                        _pendingManualDiffReview.value = ManualSnapshotDiffReview(
                            reviewId = UUID.randomUUID().toString(),
                            snapshotId = snap.id,
                            conversationId = conversationId,
                            diffs = currentDiffs,
                            draftPreview = snap.draftText.take(80),
                            model = snap.model,
                            providerLabel = snap.providerLabel,
                            createdAt = System.currentTimeMillis(),
                        )
                        return@withContext false
                    }
                } else {
                    val review = _pendingManualDiffReview.value
                    if (review == null || review.reviewId != confirmedReviewId || review.snapshotId != snap.id) {
                        return@withContext false
                    }
                    val sameDiffs = review.diffs.map { Triple(it.field, it.after, it.afterFingerprint) }.toSet() ==
                        currentDiffs.map { Triple(it.field, it.after, it.afterFingerprint) }.toSet()
                    if (!sameDiffs) {
                        _pendingManualDiffReview.value = review.copy(
                            reviewId = UUID.randomUUID().toString(),
                            diffs = currentDiffs,
                            createdAt = System.currentTimeMillis(),
                        )
                        return@withContext false
                    }
                    _pendingManualDiffReview.value = null
                }

                val qRow = db.queuedSendDao().getBySnapshot(snapshotId)
                val targetBranchLeaf = snapshotManager.expectedBranchLeafForSnapshot(snap)
                val currentLeafNow = db.conversationDao().get(conversationId)?.currentLeafId
                val branchMismatch = targetBranchLeaf != currentLeafNow
                val branchOverride = when {
                    !branchMismatch -> null
                    useOriginalBranch -> targetBranchLeaf
                    else -> null
                }
                val basePlanRaw = snapshotManager.buildPlanForSnapshot(snap, branchLeafOverride = branchOverride)
                val basePlan = if (branchOverride != null) basePlanRaw.copy(preserveBrowserLeaf = true, fixedBranchAnchor = true) else basePlanRaw
                if (basePlan.tooLarge) {
                    snapshotManager.markPaused(snap.id, "内容超出单次请求预算，已在停止原任务前拦截（草稿与队列项保留）")
                    return@withContext false
                }
                snapshotManager.updateFromPlan(snap.id, basePlan.copy(sendSnapshotId = snap.id), clearPreviousRun = branchOverride == null)
                val admit = snapshotManager.admitForManualQueue(snap.id, fixedBranchAnchor = branchOverride != null)
                if (!admit.ok) return@withContext false

                if (coordinator.busy(conversationId)) {
                    val runId = coordinator.tasks.value[conversationId]?.runId
                    if (runId != null) coordinator.stopIfCurrent(conversationId, runId) else coordinator.stop(conversationId)
                    val deadline = System.currentTimeMillis() + 5_000L
                    while (coordinator.busy(conversationId) && System.currentTimeMillis() < deadline) delay(50)
                }
                if (coordinator.busy(conversationId)) {
                    snapshotManager.markPaused(snap.id, "当前运行任务未能停止，已保留队列项未发送")
                    return@withContext false
                }
                val freshSnap = db.sendSnapshotDao().get(snap.id) ?: return@withContext false
                if (freshSnap.status != SendSnapshotStatuses.ADMITTED) return@withContext false
                val execPlan = if (branchOverride != null) {
                    basePlan.copy(sendSnapshotId = snap.id, preserveBrowserLeaf = true, fixedBranchAnchor = true)
                } else {
                    snapshotManager.buildPlanForSnapshot(freshSnap)
                }
                val started = coordinator.start(execPlan)
                if (!started) {
                    if (qRow != null && db.queuedSendDao().getBySnapshot(snap.id) == null &&
                        db.sendSnapshotDao().get(snap.id)?.status != SendSnapshotStatuses.CANCELLED
                    ) {
                        db.queuedSendDao().insert(qRow)
                    }
                    snapshotManager.markPaused(snap.id, "立即发送未能启动（会话忙或内容过长），已保留在队列并暂停")
                    return@withContext false
                }
                val runId = coordinator.tasks.value[conversationId]?.runId ?: return@withContext true
                watchers.remove(snap.id)?.cancel()
                watchers[snap.id] = scope.launch {
                    watchRunUntilSettled(conversationId, runId, snap.id, qRow, execPlan, coordinator)
                }
                true
            }
        }
    }

    private suspend fun manualHardPrecheckError(snap: SendSnapshotEntity): String? {
        val profile = container.profileForIdOrNull(snap.providerProfileId)
            ?: return "服务商配置已删除或不可用，请重新选择服务商"
        val stamps = try {
            decodeAttachmentStampsOrThrow(snap.attachmentManifestJson)
        } catch (e: Exception) {
            return "附件清单数据损坏，已暂停发送以防漏发附件（请重新添加附件后再发送）"
        }
        if (!snap.demoMode && profile.type != com.example.dalyoko.data.ProviderType.DEEPSEEK && stamps.any { !it.isImage }) {
            return "当前服务商仅支持图片附件，请移除文档附件或切换服务商后再发送"
        }
        for (stamp in stamps) {
            val path = stamp.localPath
            if (path != null) {
                val f = File(path)
                if (!f.isFile || f.length() != stamp.sizeBytes) {
                    return "附件缺失或大小已变化：${stamp.fileName}"
                }
            } else if (stamp.remoteFileId == null) {
                return "附件不可用：${stamp.fileName}"
            }
        }
        return null
    }

    private suspend fun computeManualEnvironmentDiffs(snap: SendSnapshotEntity): List<ManualSnapshotDiffItem> {
        val profile = container.profileForIdOrNull(snap.providerProfileId) ?: return emptyList()
        val out = ArrayList<ManualSnapshotDiffItem>()
        val nowBase = runCatching { ProviderBaseUrlValidator.normalize(profile.baseUrl) }
            .getOrElse { profile.baseUrl.trim().trimEnd('/') + "/" }
        if (nowBase != snap.baseUrl) {
            out += ManualSnapshotDiffItem("baseUrl", "端点", snap.baseUrl, nowBase)
        }
        val demoNow = container.settingsStore.demoModeEnabled.first()
        if (demoNow != snap.demoMode) {
            out += ManualSnapshotDiffItem(
                "demoMode", "环境与费用（演示模式）",
                if (snap.demoMode) "离线演示（不产生真实 API 费用）" else "真实环境（可能产生实际 API 费用）",
                if (demoNow) "离线演示（不产生真实 API 费用）" else "真实环境（可能产生实际 API 费用）",
            )
        }
        if (!demoNow) {
            val credNow = container.apiKeyStore.credentialVersion(snap.providerProfileId)
            if (credNow != snap.credentialVersion) {
                out += ManualSnapshotDiffItem("credentialVersion", "凭据版本", snap.credentialVersion, credNow)
            }
        }
        val policy = container.settingsStore.policySnapshot()
        if (policy.revision != snap.policyRevision) {
            out += ManualSnapshotDiffItem("policyRevision", "权限版本", snap.policyRevision.toString(), policy.revision.toString())
        }
        val budgetNow = container.settingsStore.budgetConfigSnapshot().limits.taskLimitMicros
        if (budgetNow != snap.budgetLimitMicros) {
            out += ManualSnapshotDiffItem(
                "budgetLimitMicros", "单任务预算上限",
                snap.budgetLimitMicros?.toString() ?: "未设置",
                budgetNow?.toString() ?: "未设置",
            )
        }
        val stamps = runCatching { decodeAttachmentStampsOrThrow(snap.attachmentManifestJson) }.getOrDefault(emptyList())
        for (stamp in stamps) {
            val path = stamp.localPath ?: continue
            val f = File(path)
            if (f.isFile && f.length() == stamp.sizeBytes && stamp.sha256 != null) {
                val currentHash = runCatching { sha256Hex(f) }.getOrNull()
                if (currentHash == null) {
                    out += ManualSnapshotDiffItem("attachment:${stamp.id}", "输入文件读取状态", "${stamp.fileName}（入队时版本）", "${stamp.fileName}（读取失败，无法核对内容）")
                } else if (currentHash != stamp.sha256) {
                    out += ManualSnapshotDiffItem(
                        "attachment:${stamp.id}", "输入文件内容", "${stamp.fileName}（入队时版本）", "${stamp.fileName}（内容已修改）",
                        beforeFingerprint = "${stamp.sha256}:${stamp.sizeBytes}",
                        afterFingerprint = "${currentHash}:${f.length()}",
                    )
                }
            }
        }
        val conv = db.conversationDao().get(snap.conversationId)
        val expectedBranchLeaf = snapshotManager.expectedBranchLeafForSnapshot(snap)
        if (conv != null && conv.currentLeafId != expectedBranchLeaf) {
            out += ManualSnapshotDiffItem("branch", "分支锚点", expectedBranchLeaf ?: "根节点", conv.currentLeafId ?: "根节点")
        }
        return out
    }

    private suspend fun startAutoSnapshotInternal(
        conversationId: String,
        snap: SendSnapshotEntity,
        coordinator: TaskCoordinator,
        qRow: QueuedSendEntity?,
    ): Boolean {
        // C01 chain: A -> B -> C -> D dynamic dependency to last naturally completed run's result leaf.
        val conv = db.conversationDao().get(conversationId)
        val lastRun = db.agentRunDao().getLatestForConversation(conversationId)
        if (lastRun != null) {
            if (lastRun.status != RunStatuses.COMPLETED) {
                snapshotManager.markPaused(snap.id, "前一轮未自然完成（${lastRun.status}），队列已暂停")
                return false
            }
            val lastResultLeaf = computeResultLeaf(conversationId, lastRun.id) ?: conv?.currentLeafId
            if (lastResultLeaf != null && conv != null && conv.currentLeafId != lastResultLeaf) {
                snapshotManager.markPaused(snap.id, "分支锚点已离开前一轮结果节点，队列已暂停")
                return false
            }
            if (snap.previousRunId != lastRun.id || snap.expectedLeaf != lastResultLeaf || snap.resultLeafId != lastResultLeaf) {
                val updated = db.sendSnapshotDao().updateChainAnchorIfQueued(
                    snap.id, lastRun.id, lastResultLeaf, lastResultLeaf, System.currentTimeMillis(),
                )
                if (updated != 1) return false
            }
        }
        val admit = snapshotManager.admitForAutoQueue(snap.id)
        if (!admit.ok) return false
        val admittedSnap = db.sendSnapshotDao().get(snap.id) ?: return false
        if (admittedSnap.status != SendSnapshotStatuses.ADMITTED || db.queuedSendDao().getBySnapshot(snap.id) == null) {
            return false
        }
        if (coordinator.busy(conversationId)) {
            snapshotManager.markPaused(snap.id, "会话正有任务运行，自动续发已暂停等待确认")
            return false
        }
        val execPlan = snapshotManager.buildPlanForSnapshot(admittedSnap)

        val started = coordinator.start(execPlan)
        if (!started) {
            if (qRow != null && db.queuedSendDao().getBySnapshot(snap.id) == null &&
                db.sendSnapshotDao().get(snap.id)?.status != SendSnapshotStatuses.CANCELLED
            ) {
                db.queuedSendDao().insert(qRow)
            }
            snapshotManager.markPaused(snap.id, "自动续发冲突或内容过长，已暂停等待手动确认")
            return false
        }
        val runId = coordinator.tasks.value[conversationId]?.runId ?: return true
        // Queue row and ADMITTED status remain intact until commit (`st.saved == true`).
        watchers.remove(snap.id)?.cancel()
        watchers[snap.id] = scope.launch {
            watchRunUntilSettled(conversationId, runId, snap.id, qRow, execPlan, coordinator)
        }
        return true
    }

    private suspend fun watchRunUntilSettled(
        conversationId: String,
        runId: String,
        snapshotId: String,
        qRow: QueuedSendEntity?,
        plan: TurnPlan,
        coordinator: TaskCoordinator,
    ) {
        val deadline = System.currentTimeMillis() + 15 * 60_000L
        var committedReleased = false
        var finalOutcome: String? = null
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val st = coordinator.tasks.value[conversationId]
            if (st != null && st.runId == runId) {
                if (!committedReleased && st.saved) {
                    finalizeCommitted(snapshotId, plan)
                    committedReleased = true
                }
                if (!st.running) {
                    finalOutcome = st.outcome
                    break
                }
            } else if (!coordinator.busy(conversationId)) {
                break
            }
            delay(80)
        }
        if (!committedReleased) {
            val runRow = db.agentRunDao().get(runId)
            if (runRow != null) {
                finalizeCommitted(snapshotId, plan)
                committedReleased = true
            } else {
                finalizePreCommitFailure(conversationId, snapshotId, qRow, "提交前校验未通过或未确认落库")
            }
        }
        if (finalOutcome == null) finalOutcome = db.agentRunDao().get(runId)?.status
        watchers.remove(snapshotId)

        if (committedReleased && finalOutcome == RunStatuses.COMPLETED) {
            // Direct chain continuation on long-lived drainer scope: no dependence on VM liveness or Flow dedup.
            drain(conversationId, coordinator)
        } else {
            pauseQueuedOnly(conversationId, "前序队列项未完成（${finalOutcome ?: "未提交"}），后续队列项已暂停以防自动扣费")
        }
    }

    private suspend fun pauseQueuedOnly(conversationId: String, reason: String) = withContext(Dispatchers.IO) {
        val rows = db.queuedSendDao().getByConversation(conversationId)
        for (q in rows) {
            db.sendSnapshotDao().updateStatusFrom(
                q.snapshotId, SendSnapshotStatuses.PAUSED, reason, System.currentTimeMillis(),
                listOf(SendSnapshotStatuses.QUEUED),
            )
        }
    }

    private suspend fun finalizeCommitted(snapshotId: String, plan: TurnPlan) = withContext(Dispatchers.IO) {
        val snap = db.sendSnapshotDao().get(snapshotId)
        if (snap != null && snap.status == com.example.dalyoko.harness.SendSnapshotStatuses.ADMITTED) snapshotManager.markConsumed(snapshotId)
        snapshotManager.dequeueOnly(snapshotId)
        val dirs = plan.files.mapNotNull { a ->
            a.localPath?.let { File(it).canonicalFile.parentFile }
        }.distinct().filter { it.parentFile?.name == "queued-drafts" }
        dirs.forEach { runCatching { it.deleteRecursively() } }
        Unit
    }

    internal suspend fun finalizePreCommitFailure(
        conversationId: String,
        snapshotId: String,
        qRow: QueuedSendEntity?,
        reason: String,
    ) = withContext(Dispatchers.IO) {
        val cur = db.sendSnapshotDao().get(snapshotId)
        if (cur == null || cur.status == SendSnapshotStatuses.CANCELLED) {
            // N72/T36: user explicitly removed/cancelled the item; never resurrect queue row or PAUSE over CANCELLED.
            return@withContext Unit
        }
        if (db.queuedSendDao().getBySnapshot(snapshotId) == null) {
            val pos = qRow?.position ?: ((db.queuedSendDao().maxPosition(conversationId) ?: 0L) + 1L)
            db.queuedSendDao().insert(
                QueuedSendEntity(
                    id = qRow?.id ?: snapshotId, snapshotId = snapshotId, conversationId = conversationId,
                    position = pos, createdAt = qRow?.createdAt ?: System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
        snapshotManager.markPaused(
            snapshotId,
            "消息未写入会话（${reason.take(120)}），已退回队列不会丢失；确认后可点立即发送",
        )
        Unit
    }

    /** Startup recovery for ADMITTED snapshots left by process death: never auto-resend. */
    suspend fun recoverOrphanAdmittedSnapshots(): Int = withContext(Dispatchers.IO) {
        val admitted = db.sendSnapshotDao().getAdmitted()
        val taskOwnedSnapshotIds = HashSet<String>()
        db.query("SELECT snapshotId FROM scheduled_tasks WHERE snapshotId IS NOT NULL", emptyArray<Any?>()).use { cur ->
            while (cur.moveToNext()) { cur.getString(0)?.let { taskOwnedSnapshotIds.add(it) } }
        }
        var handled = 0
        for (snap in admitted) {
            if (snap.id in taskOwnedSnapshotIds) continue
            val runId = findRunIdForSnapshot(snap.id)
            val runRow = runId?.let { db.agentRunDao().get(it) }
            val committedUserVerified = runRow != null && runCatching {
                db.messageDao().get(runRow.userMessageId)?.let { it.role == MessageRoles.USER && it.conversationId == snap.conversationId } == true
            }.getOrDefault(false)
            if (committedUserVerified) {
                snapshotManager.markConsumed(snap.id)
                snapshotManager.dequeueOnly(snap.id)
            } else {
                if (db.queuedSendDao().getBySnapshot(snap.id) == null) {
                    val pos = (db.queuedSendDao().maxPosition(snap.conversationId) ?: 0L) + 1L
                    db.queuedSendDao().insert(
                        QueuedSendEntity(snap.id, snap.id, snap.conversationId, pos, snap.createdAt, System.currentTimeMillis()),
                    )
                }
                snapshotManager.markPaused(
                    snap.id,
                    "进程重启恢复：队列项尚未确认写入会话，已保留在队列并暂停（不会自动重发），请手动确认后发送",
                )
            }
            handled++
        }
        handled
    }

    private suspend fun findRunIdForSnapshot(snapshotId: String): String? = runCatching {
        db.query(
            "SELECT runId FROM run_steps WHERE kind = 'RUN_ENV' AND detail LIKE ? ORDER BY createdAt DESC LIMIT 1",
            arrayOf("%\"sendSnapshotId\":\"$snapshotId\"%"),
        ).use { cur -> if (cur.moveToFirst()) cur.getString(0) else null }
    }.getOrNull()

    private suspend fun computeResultLeaf(conversationId: String, runId: String): String? =
        db.messageDao().getByConversation(conversationId)
            .filter {
                it.runId == runId && it.role == MessageRoles.ASSISTANT &&
                    it.status == "COMPLETED" && decodeToolCalls(it.toolCallsJson).isEmpty()
            }
            .maxByOrNull { it.createdAt }
            ?.id
}
