package com.example.dalyoko.harness

import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.MessageRoles
import kotlinx.coroutines.flow.first

suspend fun buildReadOnlyRequestProjection(
    container: AppContainer,
    plan: TurnPlan,
): Pair<List<AgentMessage>, List<ToolSpec>> {
    val snap = container.settingsStore.policySnapshot()
    val demo = plan.expectedDemoMode ?: container.settingsStore.demoModeEnabled.first()
    val mode = ExecutionPolicy.resolveEffectiveMode(plan.permissionMode, plan.taskMode)
    val policy = ExecutionPolicy(
        requestedMode = mode,
        taskMode = plan.taskMode,
        disabledTools = snap.disabledTools,
        subagentEnabled = snap.subagentEnabled,
        workspaceKey = "${snap.activeWorkspaceId}",
        revision = snap.revision,
        offlineDemo = demo,
    )
    val rawTools = ToolCatalog.tools
    val toolSource = if (demo && rawTools.none { it.spec.name == DemoShowcaseTool.TOOL_NAME }) rawTools + DemoShowcaseTool else rawTools
    val candidates = (listOf(AskUserQuestionTool()) + toolSource).distinctBy { it.spec.name }.filterNot { it.spec.name == "demo_echo" }
    val specs = candidates.filter { policy.isToolExposed(it.spec.name, it.spec.risk) }.map { it.spec }

    val skillSection = if (policy.systemPromptAllowed()) {
        val ws = when {
            plan.customWorkspaceRoot != null -> WorkspaceFiles(java.io.File(plan.customWorkspaceRoot))
            demo -> WorkspaceFiles.demoWorkspace()
            else -> WorkspaceFiles.appWorkspace()
        }
        runCatching { WorkspaceSkills { ws }.buildTaskContextSection() }.getOrDefault("")
    } else ""
    val systemPrompt = buildString {
        if (policy.systemPromptAllowed()) append(AgentSystemPrompts.BASE_TASK)
        if (plan.permissionMode == AgentPermissionMode.PLAN) append(AgentSystemPrompts.PLAN)
        append(skillSection)
    }.trim()

    val projected = if (plan.tooLarge) {
        plan.selected.map { AgentMessage(if (it.role == MessageRoles.USER) AgentRole.USER else AgentRole.ASSISTANT, it.content) }
    } else {
        plan.toRequestMessages(
            canReuseRemoteFileId = { att -> !demo && att.remoteFileId != null },
            upload = { _, _ -> "preview-remote-file-id" },
        )
    }
    val msgs = if (systemPrompt.isBlank()) projected else listOf(AgentMessage(AgentRole.SYSTEM, systemPrompt)) + projected
    return msgs to specs
}
