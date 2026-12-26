package com.example.dalyoko.harness

class TodoWriteTool : Tool {
    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "Create and update the structured task plan shown to the user. Use for multi-step tasks (3+ steps). " +
            "Keep exactly one item in_progress while working; mark items completed as soon as they are done.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "todos": {
                  "type": "array",
                  "description": "Complete current todo list (replaces previous state)",
                  "items": {
                    "type": "object",
                    "properties": {
                      "content": { "type": "string", "description": "Short imperative description of the step" },
                      "status": { "type": "string", "enum": ["pending", "in_progress", "completed"] },
                      "activeForm": { "type": "string", "description": "Present continuous label shown while running" }
                    },
                    "required": ["content", "status"]
                  }
                }
              },
              "required": ["todos"]
            }
        """.trimIndent(),
        risk = ToolRisk.READ_ONLY,
    )

    override suspend fun execute(argumentsJson: String): String {
        val items = TodoPlanCodec.parse(argumentsJson)
        return TodoPlanCodec.formatForModel(items)
    }

    companion object {
        const val TOOL_NAME = "todo_write"
    }
}
