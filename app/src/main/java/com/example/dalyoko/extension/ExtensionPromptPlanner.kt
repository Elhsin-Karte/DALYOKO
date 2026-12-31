package com.example.dalyoko.extension

import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.TurnPlan

fun isReservedMarketInput(input: String): Boolean {
    val t = input.trimStart()
    if (!t.startsWith("/")) return false
    val rest = t.removePrefix("/")
    val token = rest.substringBefore(' ').substringBefore('\n').substringBefore('\t')
    return token.startsWith("dk-", ignoreCase = true)
}

fun parseMarketCommandHead(input: String): Pair<String, String>? {
    val t = input.trim()
    if (!t.startsWith("/")) return null
    val rest = t.removePrefix("/")
    val rawCmd = rest.substringBefore(' ').substringBefore('\n').substringBefore('\t')
    if (rawCmd.isEmpty()) return null
    val args = rest.substring(rawCmd.length).trim()
    return rawCmd.lowercase() to args
}

private fun escapeTemplateDelimiterText(s: String): String =
    s.replace("</extension_template", "＜/extension_template", ignoreCase = true)

fun renderExtensionPrompt(item: ExtensionItem, args: String): String {
    val safeBody = escapeTemplateDelimiterText(item.body.trim())
    val head = "<extension_template id=\"${item.id}\" version=\"${item.version}\">\n$safeBody\n</extension_template>"
    val supplement = args.trim()
    return if (supplement.isEmpty()) head else "$head\n\n用户补充要求：\n$supplement"
}

data class PreparedPrompt(
    val extensionId: String,
    val command: String,
    val version: String,
    val bodySha256: String,
    val minHostApi: Int,
    val environment: String,
    val demoMode: Boolean,
    val workspaceKey: String,
    val conversationId: String,
    val branchLeafId: String?,
    val providerProfileId: String,
    val model: String,
    val originalDraft: String,
    val args: String,
    val expandedText: String,
    val originalDraftWasMarketCommand: Boolean,
    val createdAtMs: Long,
)

data class ExtensionPromptSnapshotContext(
    val extensionExists: Boolean,
    val currentVersion: String,
    val currentBodySha256: String,
    val currentMinHostApi: Int,
    val extensionEnabledEffective: Boolean,
    val stateReason: String?,
    val environment: String,
    val demoMode: Boolean,
    val workspaceKey: String,
    val conversationId: String,
    val branchLeafId: String?,
    val providerProfileId: String,
    val model: String,
    val draftNow: String,
    val stagedAttachmentCount: Int,
    val busyOrRunning: Boolean,
)

fun extensionPreviewInvalidReason(prepared: PreparedPrompt, now: ExtensionPromptSnapshotContext): String? {
    if (!now.extensionExists) return "模板已从目录移除，旧预览作废"
    if (!now.extensionEnabledEffective) return now.stateReason?.let { "$it；旧预览作废" } ?: "模板已停用或未通过当前环境可用性检查，旧预览作废"
    if (now.currentVersion != prepared.version ||
        now.currentBodySha256 != prepared.bodySha256 ||
        now.currentMinHostApi != prepared.minHostApi
    ) {
        return "模板版本或正文摘要已变化，旧预览作废"
    }
    if (now.environment != prepared.environment || now.demoMode != prepared.demoMode) {
        return "演示区与正式区环境已切换，旧预览作废"
    }
    if (now.workspaceKey != prepared.workspaceKey) return "工作区已切换，旧预览作废"
    if (now.conversationId != prepared.conversationId) return "会话已切换，旧预览作废"
    if (now.branchLeafId != prepared.branchLeafId) return "当前分支位置已切换，请在新分支重新生成预览"
    if (now.providerProfileId != prepared.providerProfileId) return "服务商已切换，旧预览作废"
    if (now.model != prepared.model) return "模型已切换，旧预览作废"
    if (now.stagedAttachmentCount != 0) return "输入框存在附件，首版市场模板不支持附件发送"
    if (now.draftNow != prepared.originalDraft) return "输入框内容在预览后已修改，请重新生成预览"
    if (now.busyOrRunning) return "当前会话有正在运行的任务，旧预览作废"
    return null
}

fun toExtensionTurnPlan(base: TurnPlan): TurnPlan = base.copy(
    taskMode = false,
    permissionMode = AgentPermissionMode.CHAT,
    permissionCeiling = AgentPermissionMode.CHAT,
    toolWhitelist = emptySet(),
    includeFiles = false,
    selectedAttachmentIds = emptySet(),
    budgetPoolKey = "task:user:${base.user.id}",
)

data class ExtensionBudgetCheck(
    val allowed: Boolean,
    val reason: String? = null,
    val code: String? = null,
)

fun evaluateExtensionBudget(
    inputUpperCnyMicros: Long?,
    ruleFound: Boolean,
    poolRemainingMicros: Long,
    dailyRemainingMicros: Long,
    poolRequestCount: Int,
    poolMaxRequests: Int,
    strictMode: Boolean,
): ExtensionBudgetCheck {
    if (poolRequestCount >= poolMaxRequests) {
        return ExtensionBudgetCheck(false, "本任务模型请求次数已达上限（$poolMaxRequests 次），已在发送前拦截，未发出任何请求", "MAX_REQUESTS")
    }
    val available = minOf(poolRemainingMicros, dailyRemainingMicros)
    if (poolRemainingMicros <= 0L || dailyRemainingMicros <= 0L || available <= 0L) {
        return ExtensionBudgetCheck(false, "预算剩余额度已用完（本任务剩余 ${poolRemainingMicros} micros，今日剩余 ${dailyRemainingMicros} micros），已在发送前暂停（未发出请求，草稿保留）", if (dailyRemainingMicros <= poolRemainingMicros) "DAILY_LIMIT" else "TASK_LIMIT")
    }
    if (strictMode && !ruleFound) {
        return ExtensionBudgetCheck(false, "严格预算模式下该模型未匹配价格规则，已在发送前暂停（未发出请求，草稿保留）", "UNPRICED_STRICT")
    }
    if (inputUpperCnyMicros != null && inputUpperCnyMicros >= available) {
        return ExtensionBudgetCheck(false, "剩余预算不足以支付本轮最低输出预留（输入上界估算 ${inputUpperCnyMicros} micros ≥ 可用预算 $available micros），已在发送前暂停（0 模型请求，草稿保留）", if (dailyRemainingMicros <= poolRemainingMicros) "DAILY_LIMIT" else "TASK_LIMIT")
    }
    return ExtensionBudgetCheck(true)
}
