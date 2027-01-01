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
    for (sec in extraSecrets.sortedByDescending { it.length }) {
        if (sec.length >= 3) s = s.replace(sec, "<REDACTED_SECRET>")
    }
    s = Regex("([A-Za-z][A-Za-z0-9+.-]*://)[^/\\s@\"'<>]+@").replace(s) { m ->
        m.groupValues[1] + "<userinfo-redacted>@"
    }
    s = Regex("https?://[^\\s\"'<>?]+\\?[^\\s\"'<>]+").replace(s) { m ->
        m.value.substringBefore('?') + "?<query-redacted>"
    }
    val headerNames = "(?:Authorization|x-api-key)"
    s = Regex("(?i)(\"?$headerNames\"?\\s*:\\s*)(\"[^\"\\r\\n]*\"|'[^'\\r\\n]*')").replace(s) { m ->
        val q = m.groupValues[2].take(1)
        "${m.groupValues[1]}${q}<REDACTED>$q"
    }
    s = Regex("(?m)(\"?$headerNames\"?\\s*:\\s*)(\"[^\"\\r\\n]*$|'[^'\\r\\n]*$)").replace(s) { m ->
        val q = m.groupValues[2].take(1)
        "${m.groupValues[1]}${q}<REDACTED>$q"
    }
    s = Regex("(?i)(\"?$headerNames\"?\\s*:\\s*(?:Bearer\\s+|Basic\\s+)?)(?![\"'])[^\\s,;\"'<>]+").replace(s) { m ->
        "${m.groupValues[1]}REDACTED"
    }
    val kvKey = "(?:api[_-]?key|access[_-]?token|token|secret|password|passwd)"
    s = Regex("(?i)(\"?$kvKey\"?\\s*[=:]\\s*)(\"[^\"\\r\\n]*\"|'[^'\\r\\n]*')").replace(s) { m ->
        val q = m.groupValues[2].take(1)
        "${m.groupValues[1]}$q<REDACTED>$q"
    }
    s = Regex("(?i)(\"?$kvKey\"?\\s*[=:]\\s*)(?![\"'])[^\\s&,;\"'<>]+").replace(s) { m ->
        "${m.groupValues[1]}<REDACTED>"
    }
    s = Regex("(?<![A-Za-z0-9_])(?:sk-[A-Za-z0-9_\\-]{4,}|AIza[A-Za-z0-9_\\-]{20,}|(?:ghp_|gho_|ghs_|ghr_)[A-Za-z0-9_]{16,}|github_pat_[A-Za-z0-9_]{20,}|(?:AKIA|ASIA)[0-9A-Z]{16})").replace(s, "<REDACTED_API_KEY>")
    s = Regex("(?<![A-Za-z0-9_])eyJ[A-Za-z0-9_\\-]{6,}\\.[A-Za-z0-9_\\-]{4,}(?:\\.[A-Za-z0-9_\\-]+)?").replace(s, "<REDACTED_TOKEN>")
    s = Regex("(?<![A-Za-z0-9])[A-Za-z]:[\\\\/][^\\s\"'<>|*?]*").replace(s) { m ->
        "${m.value.substring(0, 3)}<path-redacted>"
    }
    s = Regex("/(?:storage|data|sdcard|mnt)/[^\\r\\n\"'<>;，,）)\\]]+").replace(s) { m ->
        val parts = m.value.trimEnd().split('/')
        val rootPart = parts.take(minOf(3, parts.size)).joinToString("/")
        "$rootPart/<path-redacted>"
    }
    s = Regex("/(?:Users|home)/[^\\r\\n\"'<>;，,）)\\]]+").replace(s) { m ->
        val rootName = m.value.split('/').getOrElse(1) { "" }
        "/$rootName/<path-redacted>"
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
