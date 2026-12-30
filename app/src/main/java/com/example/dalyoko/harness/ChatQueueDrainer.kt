package com.example.dalyoko.harness

import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.QueuedSendEntity
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.SendSnapshotEntity
import com.example.dalyoko.data.local.decodeToolCalls
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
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
            return startSnapshotInternal(conversationId, snap, coordinator, manual = false, qRow = qRow)
        }
    }

    /**
     * Manual "send now" for snapshot ID (C02). Stops current run on conversationId (with exact run handle when known),
     * waits for idle, then re-validates and starts; queue row stays until commit.
     */
    suspend fun sendSnapshotNow(snapshotId: String, coordinator: TaskCoordinator): Boolean {
        val initial = db.sendSnapshotDao().get(snapshotId) ?: return false
        if (initial.status !in MANUAL_SENDABLE_STATUSES) return false
        val conversationId = initial.conversationId
        if (coordinator.busy(conversationId)) {
            val runId = coordinator.tasks.value[conversationId]?.runId
            if (runId != null) coordinator.stopIfCurrent(conversationId, runId) else coordinator.stop(conversationId)
            val deadline = System.currentTimeMillis() + 5_000L
            while (coordinator.busy(conversationId) && System.currentTimeMillis() < deadline) delay(50)
        }
        val mutex = convMutexes.getOrPut(conversationId) { Mutex() }
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val snap = db.sendSnapshotDao().get(snapshotId) ?: return@withContext false
                if (snap.status !in MANUAL_SENDABLE_STATUSES) return@withContext false
                if (coordinator.busy(conversationId)) return@withContext false
                val qRow = db.queuedSendDao().getBySnapshot(snapshotId)
                startSnapshotInternal(conversationId, snap, coordinator, manual = true, qRow = qRow)
            }
        }
    }

    private suspend fun startSnapshotInternal(
        conversationId: String,
        snap: SendSnapshotEntity,
        coordinator: TaskCoordinator,
        manual: Boolean,
        qRow: QueuedSendEntity?,
    ): Boolean {
        val execPlan: TurnPlan
        if (manual) {
            val basePlan = snapshotManager.buildPlanForSnapshot(snap).copy(sendSnapshotId = snap.id)
            snapshotManager.updateFromPlan(snap.id, basePlan, clearPreviousRun = true)
            val admit = snapshotManager.admit(snap.id)
            if (!admit.ok) return false
            execPlan = snapshotManager.buildPlanForSnapshot(db.sendSnapshotDao().get(snap.id) ?: return false)
        } else {
            // C01 chain: A -> B -> C -> D dynamic dependency to last naturally completed run's result leaf.
            val conv = db.conversationDao().get(conversationId)
            val lastRun = db.agentRunDao().getLatestForConversation(conversationId)
            var working = snap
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
                if (working.previousRunId != lastRun.id || working.expectedLeaf != lastResultLeaf || working.resultLeafId != lastResultLeaf) {
                    working = working.copy(
                        previousRunId = lastRun.id, resultLeafId = lastResultLeaf, expectedLeaf = lastResultLeaf,
                        updatedAt = System.currentTimeMillis(),
                    )
                    db.sendSnapshotDao().upsert(working)
                }
            }
            val admit = snapshotManager.admit(working.id)
            if (!admit.ok) return false
            execPlan = snapshotManager.buildPlanForSnapshot(db.sendSnapshotDao().get(working.id) ?: return false)
        }

        val started = coordinator.start(execPlan)
        if (!started) {
            if (qRow != null && db.queuedSendDao().getBySnapshot(snap.id) == null) {
                db.queuedSendDao().insert(qRow)
            }
            snapshotManager.markPaused(
                snap.id,
                if (manual) "立即发送未能启动（会话忙或内容过长），已保留在队列并暂停" else "自动续发冲突或内容过长，已暂停等待手动确认",
            )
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
            val s = db.sendSnapshotDao().get(q.snapshotId) ?: continue
            if (s.status == com.example.dalyoko.harness.SendSnapshotStatuses.QUEUED) {
                db.sendSnapshotDao().updateStatus(s.id, com.example.dalyoko.harness.SendSnapshotStatuses.PAUSED, reason, System.currentTimeMillis())
            }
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

    private suspend fun finalizePreCommitFailure(
        conversationId: String,
        snapshotId: String,
        qRow: QueuedSendEntity?,
        reason: String,
    ) = withContext(Dispatchers.IO) {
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
