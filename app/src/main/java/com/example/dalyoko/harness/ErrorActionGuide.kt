package com.example.dalyoko.harness

data class ErrorActionGuide(
    val kind: String,
    val title: String,
    val detail: String,
    val actionLabel: String,
)

fun guideForError(rawError: String?): ErrorActionGuide {
    val raw = rawError.orEmpty()
    val lower = raw.lowercase()
    return when {
        raw.isBlank() ->
            ErrorActionGuide("GENERIC", "暂时无法确定原因", "可查看任务步骤中的脱敏状态，或生成脱敏诊断报告后进一步排查。", "查看步骤")
        lower.contains("401") || lower.contains("unauthorized") || lower.contains("invalid key") || lower.contains("authentication") ->
            ErrorActionGuide("OPEN_API_SETTINGS", "API 密钥无效或未授权（HTTP 401）", "请到服务商设置中检查 API Key 是否填错、过期或对应错误服务商；Key 只会发送给当前选中的服务商主机。", "前往服务商设置")
        lower.contains("429") || lower.contains("rate limit") || lower.contains("too many requests") -> {
            val retryAfter = Regex("retry[- ]after[^0-9]{0,5}(\\d{1,5})", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)
                ?: Regex("\\b(\\d{1,4})\\s*(秒|s|seconds)\\b", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)
            val waitText = retryAfter?.let { "服务商建议约 $it 秒后重试；" } ?: "请稍后重试；"
            ErrorActionGuide("RETRY_AFTER_WAIT", "请求过于频繁（HTTP 429 限流）", "${waitText}系统不会自动高频重试，可在 ${retryAfter ?: "稍后"} 秒级间隔后手动重新发送或降低并发。", "稍后手动重试")
        }
        lower.contains("context length") || lower.contains("maximum context") || lower.contains("context_length_exceeded") || lower.contains("prompt is too long") || lower.contains("超出上下文") ->
            ErrorActionGuide("COMPACT_CONTEXT", "上下文超过模型窗口", "建议压缩上下文（/compact 或可编辑上下文）或移除部分历史附件后重试，原分支历史会保留。", "去压缩上下文")
        lower.contains("nospace") || lower.contains("no space left") || lower.contains("enospc") || lower.contains("storage_full") || lower.contains("存储空间不足") || lower.contains("磁盘已满") ->
            ErrorActionGuide("STORAGE_FULL", "设备存储空间不足", "可用存储不足导致写入中断。请清理应用缓存或释放手机存储空间，或更换备份保存位置；现有草稿会尽量保留。", "清理缓存或换位置")
        lower.contains("sockettimeout") || lower.contains("connection reset") || lower.contains("network") || lower.contains("unknownhost") || lower.contains("connect timed out") || lower.contains("网络") || lower.contains("连接中断") ->
            ErrorActionGuide("NETWORK_INTERRUPTED", "网络连接中断或超时", "已保留当前已生成的回复片段，可直接查看已有内容；确认网络恢复后可手动重新发送，系统不会静默重复扣费重跑。", "保留当前回复并重发")
        lower.contains("部分备份") || lower.contains("附件缺失") || lower.contains("partial") || lower.contains("missing attachment") ->
            ErrorActionGuide("MISSING_ATTACHMENTS", "备份存在未打包附件", "部分附件本地文件缺失或仅有远程标识，未打包进备份。请查看缺失清单、在原设备确认附件存在后重新导出完整备份。", "查看缺失清单")
        lower.contains("外部修改") || lower.contains("不一致") || lower.contains("conflict") || lower.contains("hash mismatch") ->
            ErrorActionGuide("EXTERNAL_FILE_CONFLICT", "文件被外部修改或版本冲突", "目标文件内容与快照预期不一致，已保护当前文件不覆盖。可查看差异，或将备份/快照内容恢复为独立副本。", "查看差异或恢复副本")
        lower.contains("不支持图片") || lower.contains("image input") || lower.contains("vision") || lower.contains("unsupported image") ->
            ErrorActionGuide("IMAGE_MODEL_UNSUPPORTED", "当前模型不支持图片输入", "请切换支持视觉图片的模型，或移除图片附件后重试。", "换模型或移除图片")
        else ->
            ErrorActionGuide("GENERIC", "操作未完成", "未能归类为常见错误类型。可查看脱敏后的错误摘要或生成脱敏诊断报告进一步定位（不导出密钥与聊天正文）。", "生成脱敏诊断报告")
    }
}
