package com.example.dalyoko.harness

data class OperationReversibility(
    val level: String,
    val label: String,
    val hint: String,
)

fun describeOperationReversibility(
    toolName: String,
    argumentsJson: String = "",
    overwrites: Boolean = false,
): OperationReversibility {
    val pathExternal = runCatching {
        val p = kotlinx.serialization.json.Json.parseToJsonElement(argumentsJson)
            .let { (it as? kotlinx.serialization.json.JsonObject)?.get("path")?.toString()?.trim('"') }.orEmpty()
        p.startsWith("/") || p.startsWith("\\\\") || Regex("^[A-Za-z]:").containsMatchIn(p)
    }.getOrDefault(argumentsJson.contains("/sdcard/"))

    if (pathExternal && (toolName == "files_write" || toolName == FileEditTool.TOOL_NAME)) {
        return OperationReversibility("视具体实现", "外部位置写入", "目标位于工作区之外，快照范围外的修改可能无法恢复；建议先确认外部位置可写回。")
    }
    return when (toolName) {
        FileExportTool.TOOL_NAME -> OperationReversibility(
            "有限",
            if (overwrites) "导出并覆盖同名文件" else "导出 PDF/Word 文件",
            "将在工作区原子生成真实 PDF/DOCX 导出文件" + (if (overwrites) "并替换同名旧文件（覆盖前内容不走逐字文本快照回滚，导出前请确认）。" else "（新文件可删除或重新导出覆盖；二进制导出不走文本行级回滚）。"),
        )
        "files_edit" -> OperationReversibility("较高", "局部文本修改", "已保留修改前内容（写前快照），在文件未被外部再改动时可安全撤销/回滚。")
        "files_write" -> if (overwrites) {
            OperationReversibility("较高", "覆盖已有文件", "已保留覆盖前快照内容，若后续未被外部修改可回滚恢复。")
        } else {
            OperationReversibility("有条件", "新建文件", "后续未被外部改动时可撤销/删除本次新建文件；若已有同名文件被覆盖则依赖快照。")
        }
        TerminalRunTool.TOOL_NAME, "terminal", "shell", "bash" ->
            OperationReversibility("不确定", "终端命令", "终端命令可能产生快照外的变化（系统设置、外部进程、临时文件等），不能承诺完全撤销。")
        "model_file_upload", "upload_document" ->
            OperationReversibility("无法通过本地撤销追回", "文档上传服务商", "文档一旦上传给服务商便无法通过本地撤销追回；如需删除远端文件请在服务商侧处理。")
        "api_budget_spend" ->
            OperationReversibility("通常无法由客户端撤回", "API 调用扣费", "模型请求已发送至服务商，可能产生费用，通常无法由客户端撤回。")
        else -> when {
            toolName.startsWith("device_") || toolName == "device_bridge" ->
                OperationReversibility("不确定", "外部应用操作", "该操作由外部应用完成（如备忘录、拨号、分享），结果由目标应用决定，本地无法直接撤销。")
            toolName == "web_fetch" || toolName.startsWith("web_") ->
                OperationReversibility("较高", "只读联网", "只读查询不修改本地文件，不产生文件改动。")
            else -> OperationReversibility("有条件", "按操作类型判断", "只读操作无副作用；涉及外部发送或状态改变的操作一旦执行可能无法通过本地撤销。")
        }
    }
}

fun reversibilityBadgeText(rev: OperationReversibility): String =
    "可恢复程度：${rev.level} · ${rev.label}。${rev.hint}"
