package com.example.dalyoko.harness

data class DiagnosticReportInput(
    val versionName: String,
    val versionCode: Long,
    val gitSha: String,
    val channelLabel: String,
    val signatureLabel: String,
    val androidRelease: String,
    val sdkInt: Int,
    val abi: String,
    val availableStorageMb: Long,
    val databaseVersion: Int,
    val runStatusCounts: Map<String, Int>,
    val activeTasks: Int,
    val recentErrorCategory: String,
    val providerTypeLabel: String,
    val backupHealthSummary: String,
    val appMemoryUsedMb: Long,
    val processRecoveryNote: String,
)

fun sanitizeDiagnosticText(raw: String, extraSecrets: List<String> = emptyList()): String {
    var s = raw
    // 1. Remove caller-supplied exact secret strings first (API keys, canary secrets).
    for (sec in extraSecrets.sortedByDescending { it.length }) {
        if (sec.length >= 3) s = s.replace(sec, "<REDACTED_SECRET>")
    }
    // 2. Authorization Bearer / Basic header values.
    s = Regex("(?i)(Authorization\\s*:\\s*(?:Bearer|Basic)\\s+)\\S+").replace(s) { m -> m.groupValues[1] + "REDACTED" }
    // 3. Common API key patterns (sk-..., sk_..., key=..., token=..., password=...).
    s = Regex("(?<![A-Za-z0-9_])sk-[A-Za-z0-9_\\-]{4,}").replace(s, "<REDACTED_API_KEY>")
    // URL query parameters first (before generic key=value redaction can alter URL shape).
    s = Regex("https?://[^\\s\"'<>?]+\\?[^\\s\"'<>]+").replace(s) { m ->
        m.value.substringBefore('?') + "?<query-redacted>"
    }
    s = Regex("(?i)\\b(api[_-]?key|access[_-]?token|token|secret|password|passwd)\\b\\s*[=:]\\s*[^\\s&,;\"'<>]+").replace(s) { m ->
        "${m.groupValues[1]}=<REDACTED>"
    }
    // Windows user profile paths (strip entire user name and file path; never keep Users\<name>).
    s = Regex("[A-Za-z]:\\\\(?:Users|Documents and Settings)\\\\[^\\s\"'<>|*?]+").replace(s) { m ->
        "${m.value.substring(0, 3)}<path-redacted>"
    }
    // 6. Android /storage or /data paths (redact whole path after root directory).
    s = Regex("/(?:storage|data|sdcard|mnt)/[^\\s\"'<>]+").replace(s) { m ->
        val parts = m.value.split('/')
        val rootPart = parts.take(minOf(3, parts.size)).joinToString("/")
        "$rootPart/<path-redacted>"
    }
    return s
}

fun formatDiagnosticReport(input: DiagnosticReportInput): String {
    val statusSummary = if (input.runStatusCounts.isEmpty()) "无记录" else input.runStatusCounts.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" }
    val raw = buildString {
        appendLine("DALЁKO 脱敏诊断报告")
        appendLine("（已脱敏；默认排除 API Key、Authorization 头、聊天正文、附件正文、系统提示词全文与私人文件完整路径。请在预览确认后自行决定是否分享。）")
        appendLine("应用版本：versionName=${input.versionName}，Build ${input.versionCode}（版本号 channel=${input.channelLabel}，gitSha=${input.gitSha}）")
        appendLine("签名与渠道：${input.signatureLabel} / ${input.channelLabel}")
        appendLine("系统与设备环境：Android ${input.androidRelease}（SDK ${input.sdkInt}），ABI=${input.abi}")
        appendLine("可用存储：${input.availableStorageMb} MB")
        appendLine("数据库版本（Database / 数据库版本）：${input.databaseVersion}")
        appendLine("任务运行状态统计：$statusSummary")
        appendLine("当前活跃任务数：${input.activeTasks}")
        appendLine("最近错误分类：${input.recentErrorCategory}")
        appendLine("服务商类型：${input.providerTypeLabel}")
        appendLine("备份状态：${input.backupHealthSummary}")
        appendLine("应用内存占用（内存）：${input.appMemoryUsedMb} MB")
        appendLine("启动恢复与迁移结果：${input.processRecoveryNote}")
    }
    return sanitizeDiagnosticText(raw)
}
