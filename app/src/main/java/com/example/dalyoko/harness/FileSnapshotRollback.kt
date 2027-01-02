package com.example.dalyoko.harness

import androidx.room.withTransaction
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.DiffKind
import com.example.dalyoko.data.local.DiffLine
import com.example.dalyoko.data.local.FileOperationDao
import com.example.dalyoko.data.local.FileOperationEntity
import com.example.dalyoko.data.local.FileSnapshotDao
import com.example.dalyoko.data.local.FileSnapshotEntity
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.RunStepEntity
import com.example.dalyoko.data.local.diffTextLines
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.booleanOrNull

object FileCommitState {
    const val PREPARED = "PREPARED"
    const val COMMITTED = "COMMITTED"
    const val FAILED = "FAILED"
    const val PENDING_REVIEW = "PENDING_REVIEW"
    const val CONFLICT = "CONFLICT"
    const val ROLLED_BACK = "ROLLED_BACK"
}

fun rollbackCopyCandidate(relativePath: String, attempt: Int = 1): String {
    val normalized = relativePath.replace('\\', '/')
    val slash = normalized.lastIndexOf('/')
    val dir = if (slash >= 0) normalized.substring(0, slash + 1) else ""
    val name = if (slash >= 0) normalized.substring(slash + 1) else normalized
    val dot = name.indexOf('.')
    val suffix = if (attempt <= 1) ".rollback-copy" else ".rollback-copy-$attempt"
    return if (dot > 0) "$dir${name.substring(0, dot)}$suffix.${name.substring(dot + 1)}" else "$dir$name$suffix"
}

internal object WorkspacePathLocks {
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun mutexFor(rootCanonicalPath: String, canonicalRelativePath: String): Mutex =
        locks.computeIfAbsent("$rootCanonicalPath\u0000$canonicalRelativePath") { Mutex() }
}

class ApprovedWriteHashRegistry {
    companion object {
        const val ABSENT = "<absent>"
    }

    private val pending = ConcurrentHashMap<String, ConcurrentLinkedQueue<String>>()

    fun record(ws: WorkspaceFiles, relativePath: String, preHash: String?) {
        val canonical = ws.canonicalRelativePath(relativePath)
        val key = "${ws.root.canonicalPath}\u0000$canonical"
        pending.computeIfAbsent(key) { ConcurrentLinkedQueue() }.offer(preHash ?: ABSENT)
    }

    internal fun consume(ws: WorkspaceFiles, canonicalRelativePath: String): String? {
        val key = "${ws.root.canonicalPath}\u0000$canonicalRelativePath"
        return pending[key]?.poll()
    }
}

/**
 * Captures and verifies the first pre-image per (run, canonical path) and persists a
 * file_operations row before delegating to files_write / files_edit. If the snapshot
 * cannot be durably stored and read back byte-identically, the original file is never touched.
 */
class SnapshottingTool(
    private val delegate: Tool,
    private val runId: String,
    private val snapshots: FileSnapshotDao,
    workspaceProvider: (() -> WorkspaceFiles)? = null,
    private val operations: FileOperationDao? = null,
    private val conversationId: String = "",
    private val approvedHashes: ApprovedWriteHashRegistry? = null,
    private val maxSnapshotBytes: Long = WorkspaceFiles.MAX_SNAPSHOT_BYTES,
    private val db: AppDatabase? = null,
) : Tool {
    private val wsProvider: () -> WorkspaceFiles = workspaceProvider ?: when (delegate) {
        is FileWriteTool -> delegate.workspaceProvider
        is FileEditTool -> delegate.workspaceProvider
        else -> ({ WorkspaceFiles.appWorkspace() })
    }

    override val spec: ToolSpec get() = delegate.spec

    override suspend fun execute(argumentsJson: String): String {
        if (spec.name != "files_write" && spec.name != FileEditTool.TOOL_NAME) {
            return delegate.execute(argumentsJson)
        }
        val rawPath = runCatching { ToolArguments.parseObject(argumentsJson).string("path") }.getOrNull()
        if (rawPath.isNullOrBlank()) return delegate.execute(argumentsJson)
        val ws = wsProvider()
        val canonical = ws.canonicalRelativePath(rawPath)
        if (canonical == ".") return delegate.execute(argumentsJson)
        val rootKey = ws.root.canonicalPath
        return WorkspacePathLocks.mutexFor(rootKey, canonical).withLock {
            executeLocked(ws, canonical, argumentsJson)
        }
    }

    private suspend fun executeLocked(ws: WorkspaceFiles, canonical: String, argumentsJson: String): String {
        currentCoroutineContext().ensureActive()
        val preBytes = try {
            ws.readBytesIfExists(canonical, maxSnapshotBytes)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            throw WorkspaceException("文件快照不可用（超过大小上限、目录或不可读），已拒绝覆盖。请另存为新文件：${e.message.orEmpty().take(120)}")
        }
        val preHash = preBytes?.let { sha256HexBytes(it) }
        val expectedBytes = computeExpectedPostBytes(ws, canonical, argumentsJson)
        val expectedPostHash = expectedBytes?.let { sha256HexBytes(it) }

        val approvedToken = approvedHashes?.consume(ws, canonical)
        if (approvedToken != null) {
            val expectedApproved = if (approvedToken == ApprovedWriteHashRegistry.ABSENT) null else approvedToken
            if (preHash != expectedApproved) {
                if (operations != null) {
                    runCatching {
                        val t = now()
                        operations?.insertIgnore(
                            baseOperation(ws, canonical, preHash, expectedPostHash, null, FileCommitState.CONFLICT, t)
                        )
                    }
                }
                val diffHint = refreshedDiffHint(ws, canonical, expectedBytes)
                throw WorkspaceException("原文件在用户确认后已发生变化，本次未写入。请查看刷新后的差异并重新确认后再写入。\n$diffHint")
            }
        }

        var effectiveOpRow = FileOperationEntity(
            id = newId(),
            runId = runId,
            conversationId = conversationId.ifBlank { runId },
            workspaceKey = ws.root.canonicalPath,
            relativePath = canonical,
            toolName = spec.name,
            existedBefore = preBytes != null,
            preHash = preHash,
            expectedPostHash = expectedPostHash,
            actualPostHash = null,
            commitState = FileCommitState.PREPARED,
            createdAt = now(),
            updatedAt = now(),
            snapshotId = null,
        )

        if (operations != null && db != null) {
            // Atomic snapshot + PREPARED operation record: crash or insert failure leaves neither row behind.
            try {
                db.withTransaction {
                    val saved = persistAndVerifySnapshot(canonical, preBytes)
                    val row = effectiveOpRow.copy(snapshotId = saved.id, updatedAt = now())
                    val inserted = operations.insertIgnore(row)
                    if (inserted == -1L) throw WorkspaceException("文件操作记录冲突，已拒绝写入。请另存为新文件")
                    effectiveOpRow = row
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: WorkspaceException) {
                throw e
            } catch (e: Throwable) {
                throw WorkspaceException("文件快照与操作记录事务写入失败（已整体回滚，未产生孤儿快照），已拒绝写入。请另存为新文件：${e.message.orEmpty().take(120)}")
            }
        } else {
            val savedSnapshot = persistAndVerifySnapshot(canonical, preBytes)
            effectiveOpRow = effectiveOpRow.copy(snapshotId = savedSnapshot.id)
            if (operations != null) {
                val inserted = try {
                    operations.insertIgnore(effectiveOpRow)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Throwable) {
                    throw WorkspaceException("文件操作记录写入失败（事务或存储异常），已拒绝写入。请另存为新文件：${e.message.orEmpty().take(120)}")
                }
                if (inserted == -1L) {
                    throw WorkspaceException("文件操作记录冲突，已拒绝写入。请另存为新文件")
                }
            }
        }

        val result: String = try {
            delegate.execute(argumentsJson)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                recordUncertainOutcome(ws, canonical, effectiveOpRow, preHash, expectedPostHash)
            }
            throw cancel
        } catch (t: Throwable) {
            recordUncertainOutcome(ws, canonical, effectiveOpRow, preHash, expectedPostHash)
            throw t
        }

        val actualHash = currentHashOf(ws, canonical)
        if (expectedPostHash == null || actualHash == expectedPostHash) {
            operations?.update(effectiveOpRow.copy(actualPostHash = actualHash, commitState = FileCommitState.COMMITTED, updatedAt = now()))
            return result
        }
        operations?.update(effectiveOpRow.copy(actualPostHash = actualHash, commitState = FileCommitState.PENDING_REVIEW, updatedAt = now()))
        throw IOException("文件写入后内容摘要与预期不一致，已标记结果待核对，未自动重试：$canonical")
    }

    private suspend fun persistAndVerifySnapshot(canonical: String, preBytes: ByteArray?): FileSnapshotEntity {
        val failureMsg = "文件快照保存失败，已拒绝覆盖原文件。请另存为新文件"
        val existing = try {
            snapshots.getForPath(runId, canonical)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Throwable) {
            throw WorkspaceException("$failureMsg（${e.message.orEmpty().take(80)}）")
        }
        if (existing == null) {
            val inserted = try {
                snapshots.insertIgnore(
                    FileSnapshotEntity(
                        id = newId(),
                        runId = runId,
                        relativePath = canonical,
                        existedBefore = preBytes != null,
                        content = preBytes,
                        createdAt = now(),
                        originalSha256 = preHashFor(preBytes),
                        originalSizeBytes = preBytes?.size?.toLong(),
                    ),
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                throw WorkspaceException("$failureMsg（${e.message.orEmpty().take(80)}）")
            }
            if (inserted == -1L) throw WorkspaceException("$failureMsg（数据库未接受写入）")
            val verified = try {
                snapshots.getForPath(runId, canonical)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                null
            }
            val matches = verified != null &&
                verified.existedBefore == (preBytes != null) &&
                when {
                    preBytes == null -> verified.content == null
                    verified.content == null -> false
                    else -> verified.content.contentEquals(preBytes)
                }
            if (!matches) throw WorkspaceException("快照回读核验不一致，已拒绝覆盖原文件。请另存为新文件")
            return verified
        }
        return existing
    }

    private suspend fun recordUncertainOutcome(
        ws: WorkspaceFiles,
        canonical: String,
        opRow: FileOperationEntity,
        preHash: String?,
        expectedPostHash: String?,
    ) {
        withContext(NonCancellable) {
            runCatching {
                val actual = currentHashOf(ws, canonical)
                val state = when {
                    actual == preHash -> FileCommitState.FAILED
                    expectedPostHash != null && actual == expectedPostHash -> FileCommitState.COMMITTED
                    else -> FileCommitState.PENDING_REVIEW
                }
                operations?.update(opRow.copy(actualPostHash = actual, commitState = state, updatedAt = now()))
            }
        }
    }

    private fun preHashFor(bytes: ByteArray?): String? = bytes?.let { sha256HexBytes(it) }

    private fun currentHashOf(ws: WorkspaceFiles, canonical: String): String? =
        runCatching { ws.readBytesIfExists(canonical, maxSnapshotBytes) }.getOrNull()?.let { sha256HexBytes(it) }

    private fun computeExpectedPostBytes(ws: WorkspaceFiles, canonical: String, argumentsJson: String): ByteArray? {
        val args = ToolArguments.parseObject(argumentsJson)
        return when (spec.name) {
            "files_write" -> {
                val content = args.string("content") ?: throw IllegalArgumentException("files_write requires content")
                content.toByteArray(Charsets.UTF_8)
            }
            FileEditTool.TOOL_NAME -> {
                val oldText = args.string("oldText").orEmpty()
                val newText = args.string("newText") ?: throw IllegalArgumentException("files_edit requires newText")
                val replaceAll = runCatching {
                    (args["replaceAll"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull
                }.getOrNull() ?: false
                val preview = ws.readText(canonical, WorkspaceFiles.MAX_READ_BYTES)
                if (preview.binary) throw IllegalArgumentException("二进制文件不支持 files_edit")
                if (preview.truncated) throw IllegalArgumentException("文件超过预览上限，无法安全局部编辑")
                TextEditCodec.apply(preview.text, oldText, newText, replaceAll).after.toByteArray(Charsets.UTF_8)
            }
            else -> null
        }
    }

    private fun refreshedDiffHint(ws: WorkspaceFiles, canonical: String, expectedBytes: ByteArray?): String {
        return runCatching {
            val current = ws.readText(canonical).text
            val planned = expectedBytes?.let { String(it, Charsets.UTF_8) }.orEmpty()
            diffTextLines(current, planned).filter { it.kind != com.example.dalyoko.data.local.DiffKind.SAME }
                .take(12)
                .joinToString("\n") { (if (it.kind == com.example.dalyoko.data.local.DiffKind.LEFT_ONLY) "- " else "+ ") + it.text.take(160) }
        }.getOrDefault("")
    }

    private fun baseOperation(
        ws: WorkspaceFiles,
        canonical: String,
        preHash: String?,
        expectedPostHash: String?,
        actualPostHash: String?,
        state: String,
        time: Long,
    ) = FileOperationEntity(
        id = newId(),
        runId = runId,
        conversationId = conversationId.ifBlank { runId },
        workspaceKey = ws.root.canonicalPath,
        relativePath = canonical,
        toolName = spec.name,
        existedBefore = preHash != null,
        preHash = preHash,
        expectedPostHash = expectedPostHash,
        actualPostHash = actualPostHash,
        commitState = state,
        createdAt = time,
        updatedAt = time,
        snapshotId = null,
    )
}

/** Strict workspace resolver that NEVER creates missing directories and NEVER falls back to default workspace. */
internal fun resolveStrictExistingWorkspaceDir(rawKey: String): WorkspaceFiles? {
    if (rawKey.isBlank()) return null
    val dir = File(rawKey)
    if (!dir.exists() || !dir.isDirectory || java.nio.file.Files.isSymbolicLink(dir.toPath())) return null
    val canonical = runCatching { dir.canonicalFile }.getOrNull() ?: return null
    if (!canonical.exists() || !canonical.isDirectory || java.nio.file.Files.isSymbolicLink(canonical.toPath())) return null
    return runCatching { WorkspaceFiles(canonical) }.getOrNull()
}

class FileOperationRecovery(
    private val db: AppDatabase,
    private val workspaceResolver: ((FileOperationEntity) -> WorkspaceFiles?)? = null,
) {
    /**
     * Startup reconciliation only reads files and updates operation metadata. It never
     * writes or deletes workspace files, so a crash after write and before COMMITTED never
     * triggers a second write or deletion. Missing original workspace is left PENDING_REVIEW (never recreated).
     */
    suspend fun recover(): Int = withContext(Dispatchers.IO) {
        val unsettled = db.fileOperationDao().getUnsettled()
            .filter { it.commitState == FileCommitState.PREPARED || it.commitState == FileCommitState.PENDING_REVIEW }
            .sortedWith(compareBy({ it.createdAt }, { it.id }))
        var reconciled = 0
        for (row in unsettled) {
            val ws = if (workspaceResolver != null) {
                runCatching { workspaceResolver.invoke(row) }.getOrNull()
            } else {
                resolveStrictExistingWorkspaceDir(row.workspaceKey)
            }
            if (ws == null) {
                // Original workspace missing/unavailable: mark DB row PENDING_REVIEW without touching or recreating directories.
                db.fileOperationDao().update(
                    row.copy(commitState = FileCommitState.PENDING_REVIEW, actualPostHash = null, updatedAt = now()),
                )
                reconciled++
                continue
            }
            val lock = WorkspacePathLocks.mutexFor(ws.root.canonicalPath, row.relativePath)
            lock.withLock {
                val fresh = db.fileOperationDao().get(row.id) ?: return@withLock
                if (fresh.commitState != FileCommitState.PREPARED && fresh.commitState != FileCommitState.PENDING_REVIEW) return@withLock
                val readResult = runCatching { ws.readBytesIfExists(row.relativePath) }
                val canRead = readResult.isSuccess
                val currentHash = readResult.getOrNull()?.let { sha256HexBytes(it) }
                val nextState = when {
                    !canRead -> FileCommitState.PENDING_REVIEW
                    row.expectedPostHash != null && currentHash == row.expectedPostHash -> FileCommitState.COMMITTED
                    currentHash == row.preHash -> FileCommitState.FAILED
                    else -> FileCommitState.PENDING_REVIEW
                }
                db.fileOperationDao().update(
                    fresh.copy(commitState = nextState, actualPostHash = currentHash, updatedAt = now()),
                )
                reconciled++
            }
        }
        reconciled
    }
}

class FileRollbackManager(
    private val db: AppDatabase,
    private val workspaceProvider: () -> WorkspaceFiles = { WorkspaceFiles.appWorkspace() },
    private val onAfterFilePersistedHook: (suspend (relativePath: String) -> Unit)? = null,
) {
    data class RollbackResult(
        val restored: Int,
        val deleted: Int,
        val failed: Int,
        val paths: List<String>,
        val errors: List<String> = emptyList(),
        val conflicts: Int = 0,
        val conflictPaths: List<String> = emptyList(),
    )

    private val mutex = Mutex()

    internal var fullRunOpsFetchCountForTest: Int = 0

    private suspend fun allRunOps(runId: String): List<FileOperationEntity> {
        fullRunOpsFetchCountForTest++
        // Ordered by SQLite implicit rowid (monotonic insertion order), never UUID lexicographic tie-break.
        return db.fileOperationDao().getByRun(runId)
    }

    /** Non-null only when all recorded operation workspaceKeys exist and agree on one canonical existing directory. */
    private fun strictWorkspaceFromOps(ops: List<FileOperationEntity>): WorkspaceFiles? {
        val keys = ops.map { it.workspaceKey }.filter { it.isNotBlank() }.distinct()
        if (keys.isEmpty()) return null
        val resolved = keys.map { resolveStrictExistingWorkspaceDir(it) ?: return null }
        val distinctRoots = resolved.map { it.root.canonicalPath }.distinct()
        return if (distinctRoots.size == 1) resolved.first() else null
    }

    private fun hasWorkspaceKeys(ops: List<FileOperationEntity>): Boolean = ops.any { it.workspaceKey.isNotBlank() }

    private fun queryDbDataVersion(): Long =
        runCatching { db.query("PRAGMA data_version", emptyArray<Any?>()).use { if (it.moveToFirst()) it.getLong(0) else 0L } }.getOrDefault(0L)

    private fun opsForSnapshot(allOps: List<FileOperationEntity>, snapshot: FileSnapshotEntity): List<FileOperationEntity> =
        allOps.filter {
            it.relativePath == snapshot.relativePath && it.commitState != FileCommitState.CONFLICT &&
                (it.snapshotId == null || it.snapshotId == snapshot.id)
        }

    private fun isCommittedState(state: String): Boolean =
        state == FileCommitState.COMMITTED || state == FileCommitState.ROLLED_BACK

    /** Verifies snapshot bytes against persisted originalSha256/size AND first linked op preHash (never self-referential). */
    private fun snapshotImageProblem(snapshot: FileSnapshotEntity, pathOps: List<FileOperationEntity>): String? {
        val bytes = snapshot.content
        if (snapshot.existedBefore && bytes == null) {
            return "快照原始字节缺失（existedBefore=true 但 content 为空），拒绝用空内容覆盖或导出"
        }
        if (bytes != null) {
            val sha = sha256HexBytes(bytes)
            if (snapshot.originalSha256 != null && snapshot.originalSha256 != sha) {
                return "快照内容与原始校验值不一致（快照已损坏，拒绝回滚或导出）"
            }
            if (snapshot.originalSizeBytes != null && bytes.size.toLong() != snapshot.originalSizeBytes) {
                return "快照字节长度与创建时记录不一致（快照已损坏，拒绝回滚或导出）"
            }
            val firstOpPreHash = pathOps.firstOrNull { it.preHash != null }?.preHash
            if (firstOpPreHash != null && sha != firstOpPreHash) {
                return "快照内容与首次写前操作 preHash 交叉校验不一致（快照或记录已损坏）"
            }
        }
        return null
    }

    suspend fun rollback(runId: String): RollbackResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            val run = db.agentRunDao().get(runId) ?: throw IllegalArgumentException("未找到该任务记录")
            if (run.status == RunStatuses.RUNNING || run.status == RunStatuses.WAITING) {
                throw IllegalStateException("任务仍在进行中，不能回滚文件")
            }
            val pending = db.fileSnapshotDao().getByRun(runId)
                .filter { it.rolledBackAt == null }
                .sortedBy { it.relativePath }
            if (pending.isEmpty()) return@withContext RollbackResult(0, 0, 0, emptyList())

            fullRunOpsFetchCountForTest = 0
            val ops = allRunOps(runId)
            var opsByPath: Map<String, List<FileOperationEntity>> = ops.groupBy { it.relativePath }
            var lastDataVersion: Long = queryDbDataVersion()
            val strictWs = strictWorkspaceFromOps(ops)
            val anyCommittedEvidence = pending.any { snap ->
                opsForSnapshot(opsByPath[snap.relativePath].orEmpty(), snap).any { isCommittedState(it.commitState) }
            }
            if (strictWs == null && (anyCommittedEvidence || hasWorkspaceKeys(ops))) {
                throw IllegalStateException("原始工作区已不存在、不可用或跨多个工作区（WORKSPACE_UNAVAILABLE），已拒绝回退到默认工作区；可用「恢复为副本/另选目录恢复」导出快照")
            }

            var restored = 0
            var deleted = 0
            var healedAlreadyRestored = 0
            var conflicts = 0
            val persistedPaths = mutableListOf<String>()
            val conflictPaths = mutableListOf<String>()
            val errors = mutableListOf<String>()

            for (snapshot in pending) {
                currentCoroutineContext().ensureActive()
                val canonical = snapshot.relativePath
                if (strictWs == null) {
                    // Pure orphan snapshots with zero operation records: never touch ANY workspace bytes.
                    conflicts++
                    conflictPaths.add(canonical)
                    errors.add("$canonical: 缺少可验证的文件操作记录，禁止自动覆盖或删除（可安全恢复为副本或导出快照）")
                    continue
                }
                val ws = strictWs
                try {
                    val persisted = WorkspacePathLocks.mutexFor(ws.root.canonicalPath, canonical).withLock {
                        val dv = queryDbDataVersion()
                        if (dv != lastDataVersion) {
                            opsByPath = allRunOps(runId).groupBy { it.relativePath }
                            lastDataVersion = dv
                        }
                        val pathOps = opsForSnapshot(opsByPath[canonical].orEmpty(), snapshot)
                        val committedOps = pathOps.filter { isCommittedState(it.commitState) }
                        val latestCommitted = committedOps.lastOrNull()
                        val expectedFinalHash = latestCommitted?.let { it.actualPostHash ?: it.expectedPostHash }
                        val hasUnresolved = pathOps.any {
                            it.commitState == FileCommitState.PREPARED || it.commitState == FileCommitState.PENDING_REVIEW
                        }
                        val imageProblem = snapshotImageProblem(snapshot, pathOps)
                        val readResult = runCatching { ws.readBytesIfExists(canonical) }
                        val readable = readResult.isSuccess
                        val currentBytes = readResult.getOrNull()
                        val currentHash = currentBytes?.let { sha256HexBytes(it) }
                        val preImageSha = snapshot.content?.let { sha256HexBytes(it) }

                        // Read failure (directory, symlink, >4 MiB limit or I/O error) is NEVER evidence of absence.
                        val alreadyAtTarget = readable && if (snapshot.existedBefore) {
                            currentHash != null && currentHash == preImageSha
                        } else {
                            currentBytes == null
                        }
                        val preconditionProblem: String? = when {
                            !readable -> {
                                val cause = readResult.exceptionOrNull()?.message?.take(80)
                                "当前文件读取失败或为目录/超过大小上限（读取失败不等于文件已删除）" + if (!cause.isNullOrBlank()) "（$cause）" else ""
                            }
                            pathOps.isEmpty() -> "缺少可验证的文件操作记录，禁止自动覆盖或删除（可安全恢复为副本）"
                            imageProblem != null -> imageProblem
                            hasUnresolved -> "存在结果待核对的操作记录（PREPARED/PENDING_REVIEW），禁止静默标记已回滚"
                            committedOps.isEmpty() -> "没有可证明已成功写入的提交记录，禁止自动覆盖或删除"
                            else -> null
                        }
                        if (preconditionProblem != null) {
                            conflicts++
                            conflictPaths.add(canonical)
                            errors.add("$canonical: $preconditionProblem，已保留当前文件")
                            false
                        } else if (alreadyAtTarget) {
                            withContext(NonCancellable) {
                                val t = now()
                                db.withTransaction {
                                    db.fileSnapshotDao().markRolledBack(listOf(snapshot.id), t)
                                    db.fileOperationDao().markRolledBackForPath(runId, canonical, t)
                                }
                            }
                            healedAlreadyRestored++
                            persistedPaths.add(canonical)
                            true
                        } else {
                            val conflictReason: String? = when {
                                expectedFinalHash == null -> "缺少已提交文件的最终版本哈希"
                                currentHash != expectedFinalHash -> "当前内容与本轮最终内容不一致（可能被后续编辑）"
                                else -> null
                            }
                            if (conflictReason != null) {
                                conflicts++
                                conflictPaths.add(canonical)
                                errors.add("$canonical: $conflictReason，已保留当前文件")
                                false
                            } else {
                                if (snapshot.existedBefore) {
                                    val preImage = snapshot.content!!
                                    ws.restoreBytes(canonical, preImage)
                                    val restoredHash = ws.readBytesIfExists(canonical)?.let { sha256HexBytes(it) }
                                    if (restoredHash != preImageSha) {
                                        throw IOException("回滚写入后哈希与快照原始哈希不一致，已保留记录待人工核对")
                                    }
                                    restored++
                                } else {
                                    ws.deleteFile(canonical)
                                    if (ws.readBytesIfExists(canonical) != null) {
                                        throw IOException("回滚删除新建文件后仍存在，已标记待人工核对")
                                    }
                                    deleted++
                                }
                                // Persist this single file's rollback state immediately, inside lock and NonCancellable.
                                withContext(NonCancellable) {
                                    val t = now()
                                    db.withTransaction {
                                        db.fileSnapshotDao().markRolledBack(listOf(snapshot.id), t)
                                        db.fileOperationDao().markRolledBackForPath(runId, canonical, t)
                                    }
                                }
                                persistedPaths.add(canonical)
                                true
                            }
                        }
                    }
                    if (persisted) runCatching { onAfterFilePersistedHook?.invoke(canonical) }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    errors.add("$canonical: ${e.message ?: e.javaClass.simpleName}")
                }
            }

            if (persistedPaths.isNotEmpty() || conflicts > 0) {
                val rolledAt = now()
                db.withTransaction {
                    db.agentRunDao().addStep(
                        RunStepEntity(
                            id = newId(),
                            runId = runId,
                            kind = "ROLLBACK",
                            title = if (conflicts > 0) "部分文件回滚冲突或未执行，已保留当前文件" else "已回滚文件快照",
                            detail = "恢复 $restored 个文件，删除新建 $deleted 个文件，失败 ${(errors.size - conflicts).coerceAtLeast(0)} 个，冲突保留 $conflicts 个" +
                                (if (healedAlreadyRestored > 0) "（另核对已恢复 $healedAlreadyRestored 个）" else ""),
                            createdAt = rolledAt,
                        ),
                    )
                }
            }
            val nonConflictFailed = (errors.size - conflicts).coerceAtLeast(0)
            RollbackResult(
                restored = restored,
                deleted = deleted,
                failed = nonConflictFailed,
                paths = (persistedPaths + conflictPaths).distinct(),
                errors = errors,
                conflicts = conflicts,
                conflictPaths = conflictPaths,
            )
        }
    }

    /** Full-file hash and full-byte comparison (no silent 64 KiB prefix truncation). Left = current, right = pre-image snapshot. */
    suspend fun rollbackDiff(runId: String, relativePath: String): List<DiffLine> = withContext(Dispatchers.IO) {
        val ops = allRunOps(runId)
        val strictWs = strictWorkspaceFromOps(ops)
        if (strictWs == null && hasWorkspaceKeys(ops)) {
            throw IllegalStateException("原始工作区已不存在或不可用（WORKSPACE_UNAVAILABLE），无法读取当前文件生成差异；可使用另选目录恢复副本")
        }
        val ws = strictWs ?: workspaceProvider()
        val canonical = ws.canonicalRelativePath(relativePath)
        val snapshot = db.fileSnapshotDao().getForPath(runId, canonical)
            ?: throw IllegalArgumentException("未找到该路径的本轮快照")
        WorkspacePathLocks.mutexFor(ws.root.canonicalPath, canonical).withLock {
            val pathOps = opsForSnapshot(db.fileOperationDao().getAllForPath(runId, canonical), snapshot)
            snapshotImageProblem(snapshot, pathOps)?.let { throw IOException(it) }
            val snapshotBytes = snapshot.content
            val snapshotSha = snapshotBytes?.let { sha256HexBytes(it) }
            val readRes = runCatching { ws.readBytesIfExists(canonical, WorkspaceFiles.MAX_SNAPSHOT_BYTES) }
            if (readRes.isFailure) {
                return@withLock listOf(
                    DiffLine(DiffKind.SAME, "【差异预览不可用】当前文件不可读取或为目录/符号链接；快照大小 ${snapshotBytes?.size ?: 0} B（未用空字符串伪造对比）"),
                )
            }
            val currentBytes = readRes.getOrNull()
            val currentSha = currentBytes?.let { sha256HexBytes(it) }
            if (currentBytes == null && snapshotBytes == null) {
                return@withLock listOf(DiffLine(DiffKind.SAME, "当前文件与写前快照均不存在（均不存在的同一状态）"))
            }
            if (currentSha != null && currentSha == snapshotSha) {
                return@withLock listOf(DiffLine(DiffKind.SAME, "当前文件与写前快照完整内容一致（SHA-256 全文件哈希校验一致，大小 ${currentBytes.size} B）"))
            }
            val isBinary = currentBytes?.any { it == 0.toByte() } == true || snapshotBytes?.any { it == 0.toByte() } == true
            val tooLargeForLineDiff = (currentBytes?.size ?: 0) > 512 * 1024 || (snapshotBytes?.size ?: 0) > 512 * 1024
            if (isBinary || tooLargeForLineDiff) {
                val kindLabel = if (isBinary) "二进制文件" else "大文件（超过 512 KiB）"
                return@withLock listOf(
                    DiffLine(DiffKind.SAME, "【$kindLabel · 版本元信息预览】仅按大小与完整 SHA-256 对比，不伪造逐行文本差异"),
                    DiffLine(DiffKind.LEFT_ONLY, "当前文件：${currentBytes?.size ?: 0} B，sha256=${currentSha?.take(16) ?: "文件不存在"}"),
                    DiffLine(DiffKind.RIGHT_ONLY, "写前快照：${snapshotBytes?.size ?: 0} B，sha256=${snapshotSha?.take(16) ?: "无"}"),
                )
            }
            val currentText = String(currentBytes ?: ByteArray(0), Charsets.UTF_8)
            val snapshotText = String(snapshotBytes ?: ByteArray(0), Charsets.UTF_8)
            diffTextLines(currentText, snapshotText)
        }
    }

    suspend fun saveCurrentVersionAsCopy(runId: String, relativePath: String): String = withContext(Dispatchers.IO) {
        val ops = allRunOps(runId)
        val strictWs = strictWorkspaceFromOps(ops)
        if (strictWs == null && hasWorkspaceKeys(ops)) {
            throw IllegalStateException("原始工作区已不存在或不可用，无法在原位置保存当前版本副本")
        }
        val ws = strictWs ?: workspaceProvider()
        val canonical = ws.canonicalRelativePath(relativePath)
        WorkspacePathLocks.mutexFor(ws.root.canonicalPath, canonical).withLock {
            val bytes = ws.readBytesIfExists(canonical) ?: throw IOException("当前文件不存在，无法保存当前版本副本：$canonical")
            val nameStart = canonical.lastIndexOf('/') + 1
            val dot = canonical.lastIndexOf('.')
            val hasExt = dot > nameStart
            val base = if (hasExt) canonical.substring(0, dot) else canonical
            val ext = if (hasExt) canonical.substring(dot) else ""
            for (attempt in 1..1000) {
                val suffix = if (attempt == 1) ".current-copy" else ".current-copy-$attempt"
                val candidate = ws.canonicalRelativePath("$base$suffix$ext")
                val created = WorkspacePathLocks.mutexFor(ws.root.canonicalPath, candidate).withLock {
                    if (!File(ws.root, candidate).exists()) {
                        ws.restoreBytes(candidate, bytes)
                        true
                    } else false
                }
                if (created) return@withLock candidate
            }
            throw IOException("无法分配不冲突的当前版本副本文件名")
        }
    }

    /** Exports snapshot bytes into an explicit user-chosen directory even if original workspace is gone. Returns absolute path. */
    suspend fun restoreAsCopyToDirectory(runId: String, relativePath: String, targetDirectory: File): String = withContext(Dispatchers.IO) {
        require(targetDirectory.exists() && targetDirectory.isDirectory && !java.nio.file.Files.isSymbolicLink(targetDirectory.toPath())) {
            "指定恢复目录不存在或不是普通目录：${targetDirectory.path}"
        }
        val targetWs = WorkspaceFiles(targetDirectory.canonicalFile)
        val ops = allRunOps(runId)
        val strictWs = strictWorkspaceFromOps(ops)
        // When original workspace is unavailable, user explicitly chose targetDirectory; still never touch default workspace.
        val nameRoot = strictWs ?: workspaceProvider()
        val canonical = nameRoot.canonicalRelativePath(relativePath)
        val snapshot = db.fileSnapshotDao().getForPath(runId, canonical)
            ?: throw IllegalArgumentException("未找到该路径的本轮快照")
        if (!snapshot.existedBefore) {
            throw IllegalArgumentException("该文件由本轮任务新建，没有可供恢复的历史版本（如需备份当前文件请用「保存当前版本副本」）")
        }
        snapshotImageProblem(snapshot, opsForSnapshot(ops, snapshot))?.let { throw IOException(it) }
        val bytes = snapshot.content ?: throw IOException("快照原始字节缺失，无法恢复副本")
        for (attempt in 1..1000) {
            val candidateName = java.io.File(rollbackCopyCandidate(canonical, attempt)).name
            val candidate = targetWs.canonicalRelativePath(candidateName)
            val created = WorkspacePathLocks.mutexFor(targetWs.root.canonicalPath, candidate).withLock {
                if (!File(targetWs.root, candidate).exists()) {
                    targetWs.restoreBytes(candidate, bytes)
                    true
                } else false
            }
            if (created) {
                val outFile = File(targetWs.root, candidate).canonicalFile
                val writtenSha = sha256HexBytes(outFile.readBytes())
                if (writtenSha != sha256HexBytes(bytes)) throw IOException("恢复副本写入后哈希校验不一致")
                return@withContext outFile.absolutePath
            }
        }
        throw IOException("无法分配不冲突的副本文件名")
    }

    /** Restores the run's pre-image into a brand-new workspace copy (workspace-relative path), never touching current file. */
    suspend fun restoreAsCopy(runId: String, relativePath: String): String = withContext(Dispatchers.IO) {
        val ops = allRunOps(runId)
        val strictWs = strictWorkspaceFromOps(ops)
        if (strictWs == null && hasWorkspaceKeys(ops)) {
            throw IllegalStateException("原始工作区已不存在或不可用（WORKSPACE_UNAVAILABLE），可使用「另选目录恢复」导出快照副本")
        }
        val ws = strictWs ?: workspaceProvider()
        val canonical = ws.canonicalRelativePath(relativePath)
        val snapshot = db.fileSnapshotDao().getForPath(runId, canonical)
            ?: throw IllegalArgumentException("未找到该路径的本轮快照")
        if (!snapshot.existedBefore) {
            throw IllegalArgumentException("该文件由本轮任务新建，没有可供恢复的历史版本（如需备份当前文件请用「保存当前版本副本」）")
        }
        snapshotImageProblem(snapshot, opsForSnapshot(ops, snapshot))?.let { throw IOException(it) }
        val bytes = snapshot.content ?: throw IOException("快照原始字节缺失，无法恢复原文件副本")
        for (attempt in 1..1000) {
            val candidate = ws.canonicalRelativePath(rollbackCopyCandidate(canonical, attempt))
            val created = WorkspacePathLocks.mutexFor(ws.root.canonicalPath, candidate).withLock {
                if (!File(ws.root, candidate).exists()) {
                    ws.restoreBytes(candidate, bytes)
                    true
                } else false
            }
            if (created) return@withContext candidate
        }
        throw IOException("无法分配不冲突的副本文件名")
    }
}
