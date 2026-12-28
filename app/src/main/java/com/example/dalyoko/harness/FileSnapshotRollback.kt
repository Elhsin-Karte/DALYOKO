package com.example.dalyoko.harness

import androidx.room.withTransaction
import com.example.dalyoko.data.local.AppDatabase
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

private object WorkspacePathLocks {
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

        val savedSnapshot = persistAndVerifySnapshot(canonical, preBytes)
        val opId = newId()
        val startAt = now()
        val opRow = FileOperationEntity(
            id = opId,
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
            createdAt = startAt,
            updatedAt = startAt,
            snapshotId = savedSnapshot.id,
        )
        if (operations != null) {
            val inserted = try {
                operations.insertIgnore(opRow)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Throwable) {
                throw WorkspaceException("文件操作记录写入失败（事务或存储异常），已拒绝写入。请另存为新文件：${e.message.orEmpty().take(120)}")
            }
            if (inserted == -1L) {
                throw WorkspaceException("文件操作记录冲突，已拒绝写入。请另存为新文件")
            }
        }

        val result: String = try {
            delegate.execute(argumentsJson)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                recordUncertainOutcome(ws, canonical, opRow, preHash, expectedPostHash)
            }
            throw cancel
        } catch (t: Throwable) {
            recordUncertainOutcome(ws, canonical, opRow, preHash, expectedPostHash)
            throw t
        }

        val actualHash = currentHashOf(ws, canonical)
        if (expectedPostHash == null || actualHash == expectedPostHash) {
            operations?.update(opRow.copy(actualPostHash = actualHash, commitState = FileCommitState.COMMITTED, updatedAt = now()))
            return result
        }
        operations?.update(opRow.copy(actualPostHash = actualHash, commitState = FileCommitState.PENDING_REVIEW, updatedAt = now()))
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

class FileOperationRecovery(
    private val db: AppDatabase,
    private val workspaceResolver: (FileOperationEntity) -> WorkspaceFiles = { row ->
        runCatching { WorkspaceFiles(File(row.workspaceKey)) }.getOrElse { WorkspaceFiles.appWorkspace() }
    },
) {
    /**
     * Startup reconciliation only reads files and updates operation metadata. It never
     * writes or deletes workspace files, so a crash after write and before COMMITTED never
     * triggers a second write or deletion.
     */
    suspend fun recover(): Int = withContext(Dispatchers.IO) {
        val unsettled = db.fileOperationDao().getUnsettled()
            .filter { it.commitState == FileCommitState.PREPARED || it.commitState == FileCommitState.PENDING_REVIEW }
            .sortedWith(compareBy({ it.createdAt }, { it.id }))
        var reconciled = 0
        for (row in unsettled) {
            val ws = runCatching { workspaceResolver(row) }.getOrNull() ?: continue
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

    private suspend fun workspaceForRun(runId: String): WorkspaceFiles {
        val opWs = db.fileOperationDao().getByRun(runId)
            .firstOrNull { it.workspaceKey.isNotBlank() && File(it.workspaceKey).isDirectory }
            ?.let { runCatching { WorkspaceFiles(File(it.workspaceKey)) }.getOrNull() }
        return opWs ?: workspaceProvider()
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

            val ws = workspaceForRun(runId)
            var restored = 0
            var deleted = 0
            var conflicts = 0
            val succeededIds = mutableListOf<String>()
            val succeededPaths = mutableListOf<String>()
            val conflictPaths = mutableListOf<String>()
            val errors = mutableListOf<String>()
            for (snapshot in pending) {
                currentCoroutineContext().ensureActive()
                val canonical = snapshot.relativePath
                WorkspacePathLocks.mutexFor(ws.root.canonicalPath, canonical).withLock {
                    try {
                        val pathOps = db.fileOperationDao().getAllForPath(runId, canonical)
                        val latestCommitted = pathOps.lastOrNull {
                            it.commitState == FileCommitState.COMMITTED || it.commitState == FileCommitState.ROLLED_BACK
                        }
                        val expectedFinalHash = latestCommitted?.let { it.actualPostHash ?: it.expectedPostHash }
                        val hasUnresolved = pathOps.any {
                            it.commitState == FileCommitState.PREPARED || it.commitState == FileCommitState.PENDING_REVIEW
                        }
                        val readResult = runCatching { ws.readBytesIfExists(canonical) }
                        val readable = readResult.isSuccess
                        val currentHash = readResult.getOrNull()?.let { sha256HexBytes(it) }
                        val preImageHash = snapshot.content?.let { sha256HexBytes(it) }

                        val conflictReason: String? = when {
                            !readable -> "当前文件不可读取或已超过快照大小上限"
                            hasUnresolved -> "存在结果待核对的操作记录"
                            expectedFinalHash != null && currentHash != expectedFinalHash ->
                                "当前内容与本轮最终内容不一致（可能被后续编辑）"
                            expectedFinalHash == null && pathOps.isNotEmpty() && currentHash != preImageHash ->
                                "当前内容与本轮回滚起点不一致"
                            else -> null
                        }

                        if (conflictReason != null) {
                            conflicts++
                            conflictPaths.add(canonical)
                            errors.add("$canonical: $conflictReason，已保留当前文件")
                        } else {
                            if (snapshot.existedBefore) {
                                val preImage = snapshot.content
                                    ?: throw IOException("快照原始字节缺失（existedBefore=true 但 content 为空），已拒绝写入空内容覆盖原文件")
                                ws.restoreBytes(canonical, preImage)
                                val restoredHash = ws.readBytesIfExists(canonical)?.let { sha256HexBytes(it) }
                                if (restoredHash != preImageHash) {
                                    throw IOException("回滚写入后哈希与快照不一致，已保留记录待人工核对")
                                }
                                restored++
                            } else {
                                ws.deleteFile(canonical)
                                deleted++
                            }
                            succeededIds.add(snapshot.id)
                            succeededPaths.add(canonical)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        errors.add("$canonical: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }
            if (succeededIds.isNotEmpty() || conflicts > 0) {
                val rolledAt = now()
                db.withTransaction {
                    if (succeededIds.isNotEmpty()) {
                        db.fileSnapshotDao().markRolledBack(succeededIds, rolledAt)
                        for (path in succeededPaths) {
                            db.fileOperationDao().markRolledBackForPath(runId, path, rolledAt)
                        }
                    }
                    db.agentRunDao().addStep(
                        RunStepEntity(
                            id = newId(),
                            runId = runId,
                            kind = "ROLLBACK",
                            title = if (conflicts > 0) "部分文件回滚冲突，已保留当前文件" else "已回滚文件快照",
                            detail = "恢复 $restored 个文件，删除新建 $deleted 个文件，失败 ${errors.size} 个，冲突保留 $conflicts 个",
                            createdAt = rolledAt,
                        ),
                    )
                }
            }
            RollbackResult(
                restored = restored,
                deleted = deleted,
                failed = errors.size - conflicts,
                paths = (succeededPaths + conflictPaths).distinct(),
                errors = errors,
                conflicts = conflicts,
                conflictPaths = conflictPaths,
            )
        }
    }

    /** Diff lines: left = current file content, right = run's original pre-image snapshot. */
    suspend fun rollbackDiff(runId: String, relativePath: String): List<DiffLine> = withContext(Dispatchers.IO) {
        val ws = workspaceForRun(runId)
        val canonical = ws.canonicalRelativePath(relativePath)
        val snapshot = db.fileSnapshotDao().getForPath(runId, canonical)
            ?: throw IllegalArgumentException("未找到该路径的本轮快照")
        WorkspacePathLocks.mutexFor(ws.root.canonicalPath, canonical).withLock {
            val currentText = runCatching { ws.readText(canonical).text }.getOrDefault("")
            val snapshotText = String(snapshot.content ?: ByteArray(0), Charsets.UTF_8)
            diffTextLines(currentText, snapshotText)
        }
    }

    /** Restores the run's pre-image into a brand-new copy, never touching the current file. */
    suspend fun restoreAsCopy(runId: String, relativePath: String): String = withContext(Dispatchers.IO) {
        val ws = workspaceForRun(runId)
        val canonical = ws.canonicalRelativePath(relativePath)
        val snapshot = db.fileSnapshotDao().getForPath(runId, canonical)
            ?: throw IllegalArgumentException("未找到该路径的本轮快照")
        if (snapshot.existedBefore && snapshot.content == null) {
            throw IOException("快照原始字节缺失，无法恢复原文件副本")
        }
        for (attempt in 1..1000) {
            val candidate = ws.canonicalRelativePath(rollbackCopyCandidate(canonical, attempt))
            val created = WorkspacePathLocks.mutexFor(ws.root.canonicalPath, candidate).withLock {
                if (!File(ws.root, candidate).exists()) {
                    ws.restoreBytes(candidate, snapshot.content ?: ByteArray(0))
                    true
                } else false
            }
            if (created) return@withContext candidate
        }
        throw IOException("无法分配不冲突的副本文件名")
    }
}
