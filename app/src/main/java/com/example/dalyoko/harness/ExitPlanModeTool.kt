package com.example.dalyoko.harness

/** Control tool: only ever advertised in PLAN mode. Approval layer switches permission mode on user consent. */
class ExitPlanModeTool : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "Request user approval to exit Plan Mode and start executing the proposed plan. " +
            "Pass the complete implementation plan; user chooses target permission mode (逐次确认 / 自动改文件) or continues planning.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "plan": {"type": "string", "description": "Complete step-by-step implementation plan for user approval"}
              },
              "required": ["plan"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.CONTROL,
    )

    override suspend fun execute(argumentsJson: String): String {
        val plan = parsePlan(argumentsJson) ?: throw IllegalArgumentException("exit_plan_mode requires a non-empty plan")
        return "用户已批准该实施计划并确认切换权限模式（原只读计划限制已解除）。请立即开始执行计划：先用 todo_write 建立或更新任务清单，再按计划修改文件并验证。计划要点：${plan.take(120)}"
    }

    companion object {
        const val TOOL_NAME = "exit_plan_mode"
        fun parsePlan(argumentsJson: String): String? = runCatching {
            ToolArguments.parseObject(argumentsJson).string("plan")?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }
}
