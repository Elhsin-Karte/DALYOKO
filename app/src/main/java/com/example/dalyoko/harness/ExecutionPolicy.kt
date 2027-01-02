package com.example.dalyoko.harness

/**
 * Single source of truth for tool exposure, auto-approval, prompt injection and
 * subagent inheritance. UI mode selection, model tool specs, runtime approval and
 * child task tool whitelists all derive from this policy.
 */
data class ExecutionPolicy(
    val requestedMode: AgentPermissionMode,
    val taskMode: Boolean,
    val disabledTools: Set<String> = emptySet(),
    val subagentEnabled: Boolean = false,
    val workspaceKey: String = "default",
    val revision: Long = 0L,
    val offlineDemo: Boolean = false,
    val permissionCeiling: AgentPermissionMode? = null,
    val approvalProfileStorageKey: String = APPROVAL_PROFILE_FOLLOW_MODE,
) {
    val effectiveMode: AgentPermissionMode = capMode(resolveEffectiveMode(requestedMode, taskMode), permissionCeiling)

    fun systemPromptAllowed(): Boolean = effectiveMode != AgentPermissionMode.CHAT

    fun isToolExposed(name: String, risk: ToolRisk): Boolean {
        if (name in disabledTools) return false
        if (offlineDemo && (risk == ToolRisk.NETWORK || risk == ToolRisk.EXECUTE || risk == ToolRisk.DEVICE)) return false
        return when (effectiveMode) {
            AgentPermissionMode.CHAT -> false
            AgentPermissionMode.PLAN ->
                risk == ToolRisk.READ_ONLY ||
                    name == ExitPlanModeTool.TOOL_NAME ||
                    name == AskUserQuestionTool.TOOL_NAME
            AgentPermissionMode.ASK, AgentPermissionMode.AUTO_EDIT ->
                name != ExitPlanModeTool.TOOL_NAME &&
                    (name != SubagentTaskTool.TOOL_NAME || subagentEnabled)
        }
    }

    fun visibleToolNames(candidates: List<ToolSpec>): Set<String> =
        candidates.filter { isToolExposed(it.name, it.risk) }.map { it.name }.toSet()

    fun autoApproves(spec: ToolSpec): Boolean = autoApprovesWithProfile(spec, approvalProfileStorageKey)

    fun autoApprovesWithProfile(spec: ToolSpec, profileKey: String): Boolean {
        if (!isToolExposed(spec.name, spec.risk)) return false
        if (spec.name == ExitPlanModeTool.TOOL_NAME || spec.name == AskUserQuestionTool.TOOL_NAME) return false
        if (spec.name == SubagentTaskTool.TOOL_NAME) return subagentAutoApproves()
        return when (profileKey) {
            APPROVAL_PROFILE_ASK_ALL -> spec.risk == ToolRisk.READ_ONLY
            APPROVAL_PROFILE_SMART_AUTO ->
                spec.risk == ToolRisk.READ_ONLY || spec.name in AUTO_EDIT_WRITE_TOOLS
            APPROVAL_PROFILE_FULL_ACCESS ->
                spec.risk == ToolRisk.READ_ONLY || spec.risk == ToolRisk.WRITE ||
                    spec.risk == ToolRisk.NETWORK || spec.risk == ToolRisk.EXECUTE
            else -> legacyAutoApproves(spec)
        }
    }

    private fun legacyAutoApproves(spec: ToolSpec): Boolean {
        if (effectiveMode == AgentPermissionMode.PLAN) return spec.risk == ToolRisk.READ_ONLY
        if (spec.risk == ToolRisk.READ_ONLY) return true
        return effectiveMode == AgentPermissionMode.AUTO_EDIT && spec.name in AUTO_EDIT_WRITE_TOOLS
    }

    fun subagentAutoApproves(): Boolean =
        subagentEnabled &&
            effectiveMode == AgentPermissionMode.AUTO_EDIT &&
            SubagentTaskTool.TOOL_NAME !in disabledTools

    fun childToolNames(): Set<String> {
        if (!subagentEnabled || effectiveMode != AgentPermissionMode.ASK && effectiveMode != AgentPermissionMode.AUTO_EDIT) {
            return emptySet()
        }
        return SubagentTaskTool.CHILD_TOOL_NAMES - disabledTools
    }

    fun withMode(mode: AgentPermissionMode, taskModeFlag: Boolean = taskMode): ExecutionPolicy =
        copy(requestedMode = mode, taskMode = taskModeFlag)

    companion object {
        const val APPROVAL_PROFILE_FOLLOW_MODE = "follow_mode"
        const val APPROVAL_PROFILE_ASK_ALL = "ask_all"
        const val APPROVAL_PROFILE_SMART_AUTO = "smart_auto"
        const val APPROVAL_PROFILE_FULL_ACCESS = "full_access"
        val APPROVAL_PROFILE_KEYS: Set<String> = setOf(
            APPROVAL_PROFILE_FOLLOW_MODE, APPROVAL_PROFILE_ASK_ALL, APPROVAL_PROFILE_SMART_AUTO, APPROVAL_PROFILE_FULL_ACCESS,
        )
        val AUTO_EDIT_WRITE_TOOLS: Set<String> = setOf("files_write", FileEditTool.TOOL_NAME, FileExportTool.TOOL_NAME)

        fun resolveEffectiveMode(requested: AgentPermissionMode, taskMode: Boolean): AgentPermissionMode =
            if (!taskMode || requested == AgentPermissionMode.CHAT) AgentPermissionMode.CHAT else requested

        fun permissionRank(mode: AgentPermissionMode): Int = when (mode) {
            AgentPermissionMode.CHAT -> 0
            AgentPermissionMode.PLAN -> 1
            AgentPermissionMode.ASK -> 2
            AgentPermissionMode.AUTO_EDIT -> 3
        }

        fun capMode(mode: AgentPermissionMode, ceiling: AgentPermissionMode?): AgentPermissionMode =
            if (ceiling == null || permissionRank(mode) <= permissionRank(ceiling)) mode else ceiling

        fun minMode(a: AgentPermissionMode, b: AgentPermissionMode): AgentPermissionMode =
            if (permissionRank(a) <= permissionRank(b)) a else b
    }
}
