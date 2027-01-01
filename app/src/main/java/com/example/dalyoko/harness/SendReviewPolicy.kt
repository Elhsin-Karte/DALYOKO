package com.example.dalyoko.harness

import com.example.dalyoko.data.local.AttachmentEntity
import java.util.Locale

const val DEFAULT_REVIEW_CHAR_THRESHOLD = 100_000L
const val DEFAULT_REVIEW_HIGH_COST_CNY_MICROS = 1_000_000L

data class SendReviewInput(
    val attachmentCount: Int,
    val contextCharCount: Long,
    val providerChanged: Boolean,
    val autoEditPermission: Boolean,
    val crossBranchReferenceCount: Int,
    val estimatedHighCostCnyMicros: Long?,
    val strictModeUnboundedEstimate: Boolean,
    val recoveredSource: String? = null,
)

fun highRiskReviewReasons(
    input: SendReviewInput,
    charThreshold: Long = DEFAULT_REVIEW_CHAR_THRESHOLD,
    highCostThresholdMicros: Long = DEFAULT_REVIEW_HIGH_COST_CNY_MICROS,
): List<String> {
    val out = ArrayList<String>()
    if (input.attachmentCount > 0) out += "包含 ${input.attachmentCount} 个附件（发送时可能上传文件内容）"
    if (input.contextCharCount > charThreshold) {
        out += "上下文约 ${input.contextCharCount} 字符，超过 ${charThreshold} 字复核阈值"
    }
    if (input.providerChanged) out += "服务商与上一条提问不同（发送目标已变化）"
    if (input.autoEditPermission) out += "使用「自动编辑」权限：模型修改白名单文件不再逐次弹窗确认"
    if (input.crossBranchReferenceCount > 0) out += "包含 ${input.crossBranchReferenceCount} 项不在当前分支上的引用消息（跨分支引用）"
    if (input.estimatedHighCostCnyMicros != null && input.estimatedHighCostCnyMicros >= highCostThresholdMicros) {
        val yuan = String.format(Locale.US, "%.2f", input.estimatedHighCostCnyMicros / 1_000_000.0)
        out += "预估输入高档费用约 ¥$yuan，达到较高费用复核线"
    }
    if (input.strictModeUnboundedEstimate) out += "严格预算模式下存在无法可靠估算 Token 上界的附件输入"
    if (!input.recoveredSource.isNullOrBlank()) out += "从${input.recoveredSource}恢复发送"
    return out
}

data class PendingSendReview(
    val snapshotId: String,
    val plan: TurnPlan,
    val reasons: List<String>,
    val providerLabel: String,
    val endpointHost: String,
    val budgetLimitCnyMicros: Long?,
    val estimatedHighCnyMicros: Long?,
    val demoMode: Boolean,
    val clearDraftAfterSend: Boolean,
    val draftTextSnapshot: String,
    val stagedSnapshot: List<AttachmentEntity>,
    val submitRevision: Long? = null,
    val stopRunningTaskBeforeStart: Boolean = false,
    val expectedRunIdToInterrupt: String? = null,
)
