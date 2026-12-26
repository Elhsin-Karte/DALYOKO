package com.example.dalyoko.harness

enum class AgentPermissionMode(
    val storageKey: String,
    val label: String,
    val summary: String,
) {
    CHAT(
        storageKey = "chat",
        label = "聊天",
        summary = "纯对话模式：不使用任何工具，不注入工作区提示或技能。",
    ),
    ASK(
        storageKey = "ask",
        label = "逐次确认",
        summary = "只读工具自动运行；写入文件、联网与执行操作前逐次征求确认。",
    ),
    AUTO_EDIT(
        storageKey = "auto_edit",
        label = "自动改文件",
        summary = "工作区文件写入自动放行并记入审批审计；联网与命令执行仍需确认。",
    ),
    PLAN(
        storageKey = "plan",
        label = "计划模式",
        summary = "仅开放只读工具，禁止任何修改；先探索工作区并输出可执行实施计划。",
    );

    companion object {
        fun fromStorage(value: String?): AgentPermissionMode =
            entries.firstOrNull { it.storageKey == value } ?: ASK
    }
}

fun unifiedModeTitle(mode: AgentPermissionMode): String = when (mode) {
    AgentPermissionMode.CHAT -> "聊天"
    AgentPermissionMode.PLAN -> "计划"
    AgentPermissionMode.ASK -> "执行 · 逐次确认"
    AgentPermissionMode.AUTO_EDIT -> "执行 · 自动改工作区文件"
}
