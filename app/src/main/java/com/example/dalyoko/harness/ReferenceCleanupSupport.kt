package com.example.dalyoko.harness

import java.io.File

enum class BatchCleanupDecision { DELETED_UNREFERENCED, KEPT_REFERENCED, KEPT_UNKNOWN }

/** Only deletes [batchDir] when both reference queries succeed and explicitly return 0. */
internal suspend fun cleanupBatchOnlyIfUnreferenced(
    batchDir: File,
    countTaskRefs: suspend () -> Long,
    countSnapshotRefs: suspend () -> Long,
): BatchCleanupDecision {
    val refsInTasks = runCatching { countTaskRefs() }.getOrNull() ?: return BatchCleanupDecision.KEPT_UNKNOWN
    val refsInSnaps = runCatching { countSnapshotRefs() }.getOrNull() ?: return BatchCleanupDecision.KEPT_UNKNOWN
    if (refsInTasks > 0L || refsInSnaps > 0L) return BatchCleanupDecision.KEPT_REFERENCED
    batchDir.deleteRecursively()
    return BatchCleanupDecision.DELETED_UNREFERENCED
}
