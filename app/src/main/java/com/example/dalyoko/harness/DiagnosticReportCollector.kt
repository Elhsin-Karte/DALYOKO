package com.example.dalyoko.harness

import android.content.Context
import android.os.Build
import android.os.StatFs
import com.example.dalyoko.AppBuildInfo
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.backup.BackupHealthStore
import com.example.dalyoko.data.backup.summarizeBackupHealth
import com.example.dalyoko.data.local.AppDatabase
import java.io.File
import kotlinx.coroutines.flow.first

private fun classifyErrorCategory(error: String?): String {
    val g = guideForError(error)
    return when (g.kind) {
        "OPEN_API_SETTINGS" -> "HTTP_401"
        "RETRY_AFTER_WAIT" -> "HTTP_429"
        "COMPACT_CONTEXT" -> "CONTEXT_LENGTH"
        "NETWORK_INTERRUPTED" -> "NETWORK_INTERRUPTED"
        "STORAGE_FULL" -> "STORAGE_FULL"
        "MISSING_ATTACHMENTS" -> "MISSING_ATTACHMENTS"
        "EXTERNAL_FILE_CONFLICT" -> "EXTERNAL_FILE_CONFLICT"
        "IMAGE_MODEL_UNSUPPORTED" -> "IMAGE_MODEL_UNSUPPORTED"
        "MODEL_UNAVAILABLE" -> "MODEL_UNAVAILABLE"
        "BALANCE_INSUFFICIENT" -> "BALANCE_INSUFFICIENT"
        else -> when {
            error.isNullOrBlank() -> "NONE"
            error.contains("NO_UPPER_BOUND_STRICT") -> "NO_UPPER_BOUND_STRICT"
            Regex("\\b403\\b").containsMatchIn(error) -> "HTTP_403"
            Regex("\\b5\\d{2}\\b").containsMatchIn(error) -> "HTTP_5XX"
            error.contains("超时") || error.contains("timeout", true) -> "TIMEOUT"
            else -> "OTHER_REDACTED_CATEGORY"
        }
    }
}

suspend fun collectDiagnosticReport(context: Context, db: AppDatabase): String {
    val info = AppBuildInfo.fromContext(context)

    val availMb = runCatching {
        val stat = StatFs(context.filesDir.absolutePath)
        (stat.availableBlocksLong * stat.blockSizeLong) / (1024L * 1024L)
    }.getOrDefault(-1L)

    val rt = Runtime.getRuntime()
    val usedMemMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)

    val statusCounts = linkedMapOf<String, Int>()
    var recentFailedError: String? = null
    var activeTasks = 0
    runCatching {
        val c = db.query("SELECT status, COUNT(*) FROM agent_runs GROUP BY status", emptyArray<Any?>())
        c.use { cur ->
            while (cur.moveToNext()) {
                val st = cur.getString(0) ?: "UNKNOWN"
                val n = cur.getInt(1)
                statusCounts[st] = n
                if (st == "RUNNING" || st == "WAITING") activeTasks += n
            }
        }
        val fc = db.query("SELECT error FROM agent_runs WHERE error IS NOT NULL AND status = 'FAILED' ORDER BY startedAt DESC, rowid DESC LIMIT 1", emptyArray<Any?>())
        fc.use { cur -> if (cur.moveToFirst() && !cur.isNull(0)) recentFailedError = cur.getString(0) }
    }

    val providerType = runCatching { SettingsStore(context).activeProviderId.first() }.getOrDefault("deepseek")
    val healthStore = BackupHealthStore(context)
    val msgCount = runCatching {
        val cc = db.query("SELECT COUNT(*) FROM messages", emptyArray<Any?>()); cc.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
    }.getOrDefault(0L)
    val attCount = runCatching {
        val cc = db.query("SELECT COUNT(*) FROM attachments", emptyArray<Any?>()); cc.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
    }.getOrDefault(0L)
    val workspaceFiles = runCatching { File(context.filesDir, "workspace").walkTopDown().count { it.isFile } }.getOrDefault(0)
    val health = summarizeBackupHealth(com.example.dalyoko.data.backup.BackupHealthState(healthStore.load(), msgCount, attCount, workspaceFiles, System.currentTimeMillis()))

    val input = DiagnosticReportInput(
        versionName = info.versionName,
        versionCode = info.versionCode,
        gitSha = info.gitSha,
        channelLabel = info.channelLabel,
        signatureLabel = info.signatureLabel,
        androidRelease = Build.VERSION.RELEASE ?: "?",
        sdkInt = Build.VERSION.SDK_INT,
        abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
        availableStorageMb = availMb,
        databaseVersion = info.roomDbVersion,
        runStatusCounts = statusCounts.toMap(),
        activeTasks = activeTasks,
        recentErrorCategory = classifyErrorCategory(recentFailedError),
        providerTypeLabel = providerType,
        backupHealthSummary = health.lastBackupLabel + "；" + health.integrityLabel,
        appMemoryUsedMb = usedMemMb,
        processRecoveryNote = "本地持久任务启动时不自动重跑付费调用，未完成任务保持待确认/待核对；非破坏性迁移由 Room 校验。",
    )
    return sanitizeDiagnosticText(formatDiagnosticReport(input), emptyList())
}
