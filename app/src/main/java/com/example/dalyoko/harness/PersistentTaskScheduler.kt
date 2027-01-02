package com.example.dalyoko.harness

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.PersistentDraftDao
import com.example.dalyoko.data.local.PersistentDraftEntity
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.data.local.ScheduledTaskEntity
import com.example.dalyoko.data.local.decodeToolCallsStrict
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class TaskRunOutcome(
    val kind: String,
    val runId: String? = null,
    val resultNodeId: String? = null,
    val reason: String? = null,
) {
    companion object {
        const val COMPLETED = "COMPLETED"
        const val BUDGET_EXCEEDED = "BUDGET_EXCEEDED"
        const val INTERRUPTED = "INTERRUPTED"
        const val RESULT_UNKNOWN = "RESULT_UNKNOWN"
    }
}

data class DraftStagedRestore(
    val available: List<AttachmentEntity>,
    val missingNames: List<String>,
    val corrupt: Boolean,
)

class PersistentDraftStore(private val dao: PersistentDraftDao) {
    suspend fun save(conversationId: String, text: String, staged: List<AttachmentEntity>, expectedLeafId: String?) {
        if (text.isBlank() && staged.isEmpty()) {
            dao.delete(conversationId)
            return
        }
        dao.upsert(PersistentDraftEntity(conversationId, text, serializeStaged(staged), expectedLeafId, System.currentTimeMillis()))
    }

    suspend fun load(conversationId: String): PersistentDraftEntity? = dao.get(conversationId)
    suspend fun loadStaged(conversationId: String): List<AttachmentEntity> =
        deserializeStaged(dao.get(conversationId)?.stagedJson ?: "[]")
    suspend fun clear(conversationId: String) = dao.delete(conversationId)
    suspend fun clearIfUnchanged(expected: PersistentDraftEntity): Boolean =
        dao.deleteIfRowMatches(expected.conversationId, expected.text, expected.stagedJson, expected.updatedAt) == 1
    fun observe(conversationId: String): Flow<PersistentDraftEntity?> = dao.observe(conversationId)

    companion object {
        fun serializeStaged(staged: List<AttachmentEntity>): String =
            buildJsonArray {
                staged.forEach { a ->
                    add(
                        buildJsonObject {
                            put("id", JsonPrimitive(a.id))
                            put("fileName", JsonPrimitive(a.fileName))
                            put("mimeType", JsonPrimitive(a.mimeType ?: "application/octet-stream"))
                            put("sizeBytes", JsonPrimitive(a.sizeBytes))
                            put("localPath", a.localPath?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
                            put("isImage", JsonPrimitive(a.isImage))
                        },
                    )
                }
            }.toString()

        fun deserializeStaged(jsonText: String): List<AttachmentEntity> =
            deserializeStagedDetailed(jsonText).available

        fun deserializeStagedDetailed(jsonText: String): DraftStagedRestore {
            if (jsonText.isBlank()) return DraftStagedRestore(emptyList(), emptyList(), true)
            val arr = try {
                com.example.dalyoko.data.JsonDepthGuard.ensureWithin(jsonText)
                Json.parseToJsonElement(jsonText).jsonArray
            } catch (_: Exception) {
                return DraftStagedRestore(emptyList(), emptyList(), true)
            }
            val available = ArrayList<AttachmentEntity>()
            val missingNames = ArrayList<String>()
            for (el in arr) {
                val o = el as? kotlinx.serialization.json.JsonObject
                if (o == null) {
                    missingNames.add("未知附件")
                    continue
                }
                val name = (o["fileName"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: "附件"
                val id = (o["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                if (id == null) {
                    missingNames.add(name)
                    continue
                }
                val mime = (o["mimeType"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "application/octet-stream"
                val size = (o["sizeBytes"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                val pathEl = (o["localPath"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                val localFile = pathEl?.takeIf { it.isNotBlank() && it != "null" }?.let { p -> File(p).takeIf { f -> f.isFile } }
                if (localFile == null) {
                    missingNames.add(name)
                    continue
                }
                val isImg = (o["isImage"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
                available += AttachmentEntity(
                    id = id, conversationId = "", messageId = "", fileId = "restored-$id",
                    fileName = name, mimeType = mime, sizeBytes = size, localPath = localFile.absolutePath, isImage = isImg,
                    createdAt = System.currentTimeMillis(),
                )
            }
            return DraftStagedRestore(available, missingNames, false)
        }

        private val Json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    }
}

/** Only an unambiguous terminal answer can prove completion after restart. */
internal suspend fun finalScheduledAnswer(db: AppDatabase, conversationId: String, runId: String): String? {
    val rows = db.messageDao().getByConversation(conversationId).filter { it.runId == runId }
    val parents = rows.mapNotNullTo(hashSetOf()) { it.parentId }
    val last = rows.singleOrNull { it.id !in parents } ?: return null
    if (last.role != MessageRoles.ASSISTANT || last.status != "COMPLETED" || last.content.isBlank()) return null
    val calls = last.toolCallsJson
    if (!calls.isNullOrBlank() && runCatching { decodeToolCallsStrict(calls).isEmpty() }.getOrDefault(false).not()) return null
    return last.id
}

class PersistentTaskScheduler(
    private val db: AppDatabase,
    private val scope: CoroutineScope,
    private val executor: suspend (ScheduledTaskEntity) -> TaskRunOutcome,
    private val stopper: (String) -> Unit = {},
    private val onWakeRequested: (() -> Unit)? = null,
) {
    private val mutex = Mutex()
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private fun isCurrentJob(taskId: String, self: Job): Boolean =
        synchronized(activeJobs) { activeJobs[taskId] === self }

    fun observeAll(): Flow<List<ScheduledTaskEntity>> = db.scheduledTaskDao().observeAll()
    fun observeByConversation(conversationId: String): Flow<List<ScheduledTaskEntity>> =
        db.scheduledTaskDao().observeByConversation(conversationId)
    suspend fun getAll(): List<ScheduledTaskEntity> = db.scheduledTaskDao().getAll()
    suspend fun get(id: String): ScheduledTaskEntity? = db.scheduledTaskDao().get(id)

    suspend fun enqueue(
        conversationId: String,
        draftText: String,
        title: String,
        attachmentRefsJson: String = "[]",
        branchLeafId: String? = null,
        providerProfileId: String = "deepseek",
        model: String = "deepseek-flash",
        permissionMode: String = "ASK",
        snapshotId: String? = null,
        toolGroupsJson: String = "[]",
        initialState: String = ScheduleStates.PENDING_CONFIRM,
    ): ScheduledTaskEntity {
        val now = System.currentTimeMillis()
        val entity = ScheduledTaskEntity(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            snapshotId = snapshotId,
            state = initialState,
            title = title.ifBlank { draftText.take(20).ifBlank { "持久化任务" } },
            draftText = draftText,
            attachmentRefsJson = attachmentRefsJson,
            branchLeafId = branchLeafId,
            providerProfileId = providerProfileId,
            model = model,
            permissionMode = permissionMode,
            lastRunId = null,
            lastResultNodeId = null,
            reason = if (initialState == ScheduleStates.PENDING_CONFIRM) "等待用户确认后执行，不会自动扣费" else null,
            createdAt = now,
            updatedAt = now,
            toolGroupsJson = toolGroupsJson,
        )
        db.scheduledTaskDao().upsert(entity)
        onWakeRequested?.invoke()
        return entity
    }

    /** Startup / process-restart recovery. NEVER starts model calls automatically. */
    suspend fun recoverOnStartup(): List<ScheduledTaskEntity> = mutex.withLock {
        val rows = db.scheduledTaskDao().getAll()
        val now = System.currentTimeMillis()
        for (t in rows) {
            if (t.state != ScheduleStates.RUNNING) continue
            if (activeJobs.containsKey(t.id)) continue
            val lastRun = t.lastRunId?.let { runId -> db.agentRunDao().get(runId) }
            val directResult = if (lastRun?.status == RunStatuses.COMPLETED && lastRun.conversationId == t.conversationId) {
                finalScheduledAnswer(db, t.conversationId, lastRun.id)
            } else null
            val snapId = t.snapshotId
            val snapshotRecoveredRun = if (directResult == null && t.lastRunId == null && snapId != null) {
                val candidates = runCatching {
                    db.agentRunDao().getStepsByKindForConversation(t.conversationId, "RUN_ENV")
                        .filter { st ->
                            st.createdAt >= t.updatedAt &&
                                runCatching { org.json.JSONObject(st.detail).optString("sendSnapshotId", "") }.getOrDefault("") == snapId
                        }
                        .map { it.runId }.distinct()
                        .mapNotNull { rid -> db.agentRunDao().get(rid) }
                        .filter { r -> r.conversationId == t.conversationId && r.status == RunStatuses.COMPLETED && r.startedAt >= t.updatedAt }
                        .distinctBy { it.id }
                }.getOrDefault(emptyList())
                candidates.singleOrNull()
            } else null
            val effectiveRun = lastRun ?: snapshotRecoveredRun
            val result = directResult ?: snapshotRecoveredRun?.let { finalScheduledAnswer(db, t.conversationId, it.id) }
            if (result != null && effectiveRun != null) {
                db.scheduledTaskDao().updateState(
                    t.id, ScheduleStates.COMPLETED, "恢复检查发现该次运行已完成，直接关联结果，不重跑扣费",
                    effectiveRun.id, result, now,
                )
            } else {
                db.scheduledTaskDao().updateState(
                    t.id, ScheduleStates.RESULT_REVIEW,
                    "进程恢复：未找到本次任务的完整回答，请核对后手动决定是否重试，不会自动执行。",
                    t.lastRunId, null, now,
                )
            }
        }
        db.scheduledTaskDao().getAll()
    }

    suspend fun confirmAndRun(taskId: String): Boolean {
        val currentState = db.scheduledTaskDao().get(taskId)?.state ?: return false
        if (currentState !in setOf(ScheduleStates.PENDING_CONFIRM, ScheduleStates.WAITING_BUDGET, ScheduleStates.INTERRUPTED, ScheduleStates.RESULT_REVIEW)) return false
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self: Job = coroutineContext.job
            try {
                val task = mutex.withLock {
                    if (!isCurrentJob(taskId, self)) return@withLock null
                    val t = db.scheduledTaskDao().get(taskId) ?: return@withLock null
                    // State must still equal the state observed at confirmAndRun entry: a concurrent stopTask()
                    // that landed in INTERRUPTED before job registration must not be treated as runnable here.
                    if (t.state != currentState) return@withLock null
                    // Keep lastRunId null while RUNNING: crash recovery must never attach an older run's COMPLETED result.
                    db.scheduledTaskDao().updateState(taskId, ScheduleStates.RUNNING, "用户确认后正在执行", null, null, System.currentTimeMillis())
                    t
                } ?: return@launch

                val outcome = try {
                    executor(task)
                } catch (c: CancellationException) {
                    withContext(NonCancellable) { mutex.withLock {
                        if (isCurrentJob(taskId, self) && db.scheduledTaskDao().get(taskId)?.state == ScheduleStates.RUNNING) {
                            db.scheduledTaskDao().updateState(
                                taskId, ScheduleStates.INTERRUPTED, "任务已取消/停止，不会自动继续扣费", null, null, System.currentTimeMillis(),
                            )
                        }
                    } }
                    throw c
                } catch (e: Exception) {
                    TaskRunOutcome(TaskRunOutcome.RESULT_UNKNOWN, reason = e.message ?: "执行异常，结果待核对")
                }

                withContext(NonCancellable) { mutex.withLock {
                    if (!isCurrentJob(taskId, self)) return@withLock
                    val cur = db.scheduledTaskDao().get(taskId) ?: return@withLock
                    if (cur.state != ScheduleStates.RUNNING) return@withLock
                    val now = System.currentTimeMillis()
                    when (outcome.kind) {
                        TaskRunOutcome.COMPLETED -> db.scheduledTaskDao().updateState(
                            taskId, ScheduleStates.COMPLETED, outcome.reason ?: "执行完成", outcome.runId ?: cur.lastRunId, outcome.resultNodeId, now,
                        )
                        TaskRunOutcome.BUDGET_EXCEEDED -> db.scheduledTaskDao().updateState(
                            taskId, ScheduleStates.WAITING_BUDGET, outcome.reason ?: "预算不足已暂停，追加预算后手动继续；不会自动切换服务商或自动扣费", outcome.runId ?: cur.lastRunId, outcome.resultNodeId, now,
                        )
                        TaskRunOutcome.INTERRUPTED -> db.scheduledTaskDao().updateState(
                            taskId, ScheduleStates.INTERRUPTED, outcome.reason ?: "已中断，未自动重跑", outcome.runId ?: cur.lastRunId, outcome.resultNodeId, now,
                        )
                        else -> db.scheduledTaskDao().updateState(
                            taskId, ScheduleStates.RESULT_REVIEW, outcome.reason ?: "执行结果未完全确认，已转结果待核对，不自动重跑扣费", outcome.runId ?: cur.lastRunId, outcome.resultNodeId, now,
                        )
                    }
                } }
            } finally {
                activeJobs.remove(taskId, self)
            }
        }
        val registered = synchronized(activeJobs) {
            if (activeJobs.containsKey(taskId)) {
                false
            } else {
                activeJobs[taskId] = job
                true
            }
        }
        if (!registered) {
            job.cancel()
            return false
        }
        job.invokeOnCompletion { activeJobs.remove(taskId, job) }
        return job.start()
    }

    suspend fun stopTask(taskId: String) = mutex.withLock {
        val task = db.scheduledTaskDao().get(taskId) ?: return@withLock
        val active = activeJobs.remove(taskId)
        if (active == null && task.state != ScheduleStates.RUNNING && task.state != ScheduleStates.PENDING_CONFIRM) return@withLock
        // Cancel any registered job even inside confirmAndRun's startup window before DB state becomes RUNNING.
        active?.cancel()
        if (active != null && task.state == ScheduleStates.RUNNING) runCatching { stopper(task.conversationId) }
        db.scheduledTaskDao().updateState(
            taskId, ScheduleStates.INTERRUPTED, "已手动停止，不会自动继续扣费", task.lastRunId, task.lastResultNodeId, System.currentTimeMillis(),
        )
        Unit
    }

    suspend fun deleteTask(taskId: String) = mutex.withLock {
        activeJobs.remove(taskId)?.cancel()
        db.scheduledTaskDao().deleteById(taskId)
        Unit
    }

    fun isActive(taskId: String): Boolean = activeJobs[taskId]?.isActive == true

    companion object {
        const val WAKE_JOB_ID = 68061

        fun buildWakeJobInfo(context: Context, minLatencyMs: Long = 8_000L): JobInfo =
            JobInfo.Builder(WAKE_JOB_ID, ComponentName(context, PersistentTaskJobService::class.java))
                .setMinimumLatency(minLatencyMs)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                .setPersisted(false)
                .build()

        fun scheduleSystemWakeUp(context: Context, minLatencyMs: Long = 8_000L) {
            runCatching {
                val js = context.getSystemService(JobScheduler::class.java)
                js?.schedule(buildWakeJobInfo(context, minLatencyMs))
            }
        }
    }
}

object BackgroundWakeCheck {
    suspend fun run(context: Context, container: com.example.dalyoko.AppContainer): Int {
        val recovered = container.persistentTaskScheduler.recoverOnStartup()
        return recovered.count { it.state in ScheduleStates.DISPLAY_STATES }
    }
}
