package com.example.dalyoko.harness

data class ErrorActionGuide(
    val kind: String,
    val title: String,
    val detail: String,
    val actionLabel: String,
)

private val status401Regex = Regex("(?<![0-9])401(?![0-9])")
private val status402Regex = Regex("(?<![0-9])402(?![0-9])")
private val status404Regex = Regex("(?<![0-9])404(?![0-9])")
private val status429Regex = Regex("(?<![0-9])429(?![0-9])")
private val balanceWordRegex = Regex("(?<![A-Za-z])balance(?![A-Za-z])")

fun guideForError(rawError: String?): ErrorActionGuide {
    val raw = rawError.orEmpty()
    val lower = raw.lowercase()
    return when {
        raw.isBlank() ->
            ErrorActionGuide("GENERIC", "暂时无法确定原因", "发生了什么：未返回明确错误文本；数据未因提示而改变。下一步：查看任务步骤中的脱敏状态，或生成脱敏诊断报告排查。", "查看步骤")
        status401Regex.containsMatchIn(raw) || lower.contains("unauthorized") || lower.contains("invalid key") || lower.contains("authentication") ->
            ErrorActionGuide("OPEN_API_SETTINGS", "API 密钥无效或未授权（HTTP 401）", "发生了什么：当前服务商拒绝了密钥；本次请求未成功执行，失败请求不产生已确认扣费。下一步：到服务商设置检查 Key 是否填错、过期或选错服务商（Key 只发给当前 profile 主机）。", "修改密钥")
        status402Regex.containsMatchIn(raw) || lower.contains("insufficient balance") || lower.contains("insufficient_quota") || balanceWordRegex.containsMatchIn(lower) || lower.contains("余额不足") || lower.contains("欠费") ->
            ErrorActionGuide("BALANCE_INSUFFICIENT", "服务商账户余额不足", "发生了什么：服务商返回余额不足或欠费，模型未生成完整结果；已在账本中预留的费用按规则结算或待核对。下一步：到服务商官网充值，或切换其他有余额的服务商后再发送。", "更换服务商")
        status429Regex.containsMatchIn(raw) || lower.contains("rate limit") || lower.contains("too many requests") -> {
            val retryAfter = Regex("retry[- ]after[^0-9]{0,5}(\\d{1,5})", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)
                ?: Regex("\\b(\\d{1,4})\\s*(秒|s|seconds)\\b", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)
            val waitText = retryAfter?.let { "服务商建议约 $it 秒后重试；" } ?: "请稍后重试；"
            ErrorActionGuide("RETRY_AFTER_WAIT", "请求过于频繁（HTTP 429 限流）", "发生了什么：触发服务商限流，系统不会自动高频重试。下一步：${waitText}等待后在合适间隔手动重试或降低并发，原草稿/历史不丢失。", "稍后手动重试")
        }
        lower.contains("context length") || lower.contains("maximum context") || lower.contains("context_length_exceeded") || lower.contains("prompt is too long") || lower.contains("超出上下文") ->
            ErrorActionGuide("COMPACT_CONTEXT", "上下文超过模型窗口", "发生了什么：本次输入超出模型上下文容量；本地历史数据完整保留，本次失败请求未产生有效模型费用。下一步：压缩上下文或移除部分历史附件后重试。", "去压缩上下文")
        lower.contains("不支持图片") || lower.contains("image input") || lower.contains("unsupported image") ->
            ErrorActionGuide("IMAGE_MODEL_UNSUPPORTED", "当前模型不支持图片输入", "发生了什么：所选模型不支持图片块；本地图片文件未修改。下一步：切换支持视觉输入的模型，或移除图片附件后重试。", "换模型或移除图片")
        (lower.contains("model") && (lower.contains("not found") || lower.contains("does not exist") || lower.contains("unavailable") || lower.contains("invalid") || status404Regex.containsMatchIn(raw))) || lower.contains("模型不可用") || lower.contains("模型不存在") || lower.contains("无法使用所选模型") ->
            ErrorActionGuide("MODEL_UNAVAILABLE", "此服务商暂时无法使用所选模型", "发生了什么：服务商拒绝了所选模型名（不存在、未开通或暂不可用）；未产生有效模型输出。下一步：切换该服务商支持的模型或更换服务商后重试。", "切换模型")
        lower.contains("nospace") || lower.contains("no space left") || lower.contains("enospc") || lower.contains("storage_full") || lower.contains("存储空间不足") || lower.contains("磁盘已满") ->
            ErrorActionGuide("STORAGE_FULL", "设备存储空间不足", "发生了什么：可用存储不足导致写入或备份中断；旧备份文件与已落库数据保持可用，不涉及模型扣费。下一步：清理空间或更换备份保存位置后重试。", "清理空间或换位置")
        lower.contains("部分备份") || lower.contains("附件缺失") || lower.contains("missing attachment") ->
            ErrorActionGuide("MISSING_ATTACHMENTS", "备份存在未打包附件", "发生了什么：部分附件本地文件缺失或仅有远程标识，未打包进备份；已打包消息与其他附件数据不受影响。下一步：查看缺失清单并在原设备补齐文件后重新导出。", "查看缺失清单")
        lower.contains("外部修改") || lower.contains("不一致") || lower.contains("conflict") || lower.contains("hash mismatch") ->
            ErrorActionGuide("EXTERNAL_FILE_CONFLICT", "文件被外部修改或版本冲突", "发生了什么：目标文件在任务结束前后被外部改动；当前文件数据已保护不被覆盖。下一步：查看差异对比，或将写前快照恢复为独立副本。", "查看差异或恢复副本")
        lower.contains("sockettimeout") || lower.contains("connection reset") || lower.contains("network") || lower.contains("unknownhost") || lower.contains("connect timed out") || lower.contains("网络") || lower.contains("连接中断") || lower.contains("断网") ->
            ErrorActionGuide("NETWORK_INTERRUPTED", "网络连接中断或超时", "发生了什么：传输中断，服务端最终完成状态未知；已收到的回复片段已保留在本地，已发出的请求可能已产生费用（见账本待核对项）。下一步：先查看已有内容，确认网络恢复后再手动重试，重试前留意重复计费提醒。", "保留内容，确认后重试")
        else ->
            ErrorActionGuide("GENERIC", "操作未完成", "发生了什么：未命中已知错误类别，已保留已有数据；费用以账本结算/待核对记录为准。下一步：查看脱敏错误摘要或生成脱敏诊断报告（不含密钥与聊天正文）定位。", "查看脱敏详情")
    }
}
