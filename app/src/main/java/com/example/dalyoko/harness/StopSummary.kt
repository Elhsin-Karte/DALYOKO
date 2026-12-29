package com.example.dalyoko.harness

data class StopSummaryInput(
    val generatedChars: Int,
    val modelRequestsStarted: Int,
    val lastModelRequestCompleted: Boolean,
    val committedFileOpsCount: Int,
    val filesTouchedCount: Int,
    val remainingPlannedSteps: Int,
    val cancelledDuringToolExecution: Boolean = false,
)

fun buildStopSummaryText(input: StopSummaryInput): String {
    val sb = StringBuilder()
    sb.append("任务已停止。")
    if (input.modelRequestsStarted <= 0) {
        sb.append("本次尚未发送模型请求（0 次请求），未产生模型调用计费。")
    } else {
        sb.append("已发起 ${input.modelRequestsStarted} 次模型请求。")
        when {
            input.lastModelRequestCompleted -> sb.append("最后一次模型请求已返回结果，服务商将按实际用量计费。")
            else -> sb.append("最后一次模型请求已发送但尚未完成，服务商可能已经计费（请留意账本待核对项）。")
        }
    }
    if (input.generatedChars > 0) {
        sb.append("已生成 ${input.generatedChars} 字内容，已保留在对话记录中。")
    } else {
        sb.append("已生成 0 字可见正文。")
    }
    if (input.committedFileOpsCount > 0) {
        val undoNote = if (input.cancelledDuringToolExecution) "（其中含停止时正在执行的工具，需核对最终文件状态）" else ""
        sb.append("已完成 ${input.committedFileOpsCount} 项文件修改（涉及 ${input.filesTouchedCount} 处文件操作），在写前快照保护范围内可撤销/回滚$undoNote。")
    } else {
        sb.append("未提交新的文件修改。")
    }
    if (input.remainingPlannedSteps > 0) {
        sb.append("未执行剩余 ${input.remainingPlannedSteps} 个步骤，不会自动续跑。")
    } else {
        sb.append("未执行后续未开始的步骤，不会自动续跑。")
    }
    return sb.toString()
}
