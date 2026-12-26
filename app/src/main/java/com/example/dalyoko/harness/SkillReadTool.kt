package com.example.dalyoko.harness

class SkillReadTool(
    private val workspaceSkills: WorkspaceSkills = WorkspaceSkills(),
) : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "Read the full instructions of a local workspace skill by its directory name under skills/.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "name": {"type": "string", "description": "Skill directory name, letters/digits/underscore/hyphen (1-40 chars)"}
              },
              "required": ["name"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.READ_ONLY,
    )

    override suspend fun execute(argumentsJson: String): String {
        val name = ToolArguments.parseObject(argumentsJson).string("name")?.trim().orEmpty()
        require(WorkspaceSkills.SKILL_NAME_REGEX.matches(name)) { "非法的技能名称：$name" }
        return workspaceSkills.loadSkillBody(name)
    }

    companion object {
        const val TOOL_NAME = "skill_read"
    }
}
