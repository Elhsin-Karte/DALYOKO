package com.example.dalyoko.harness

class DemoModelProvider : ModelProvider {
    override suspend fun complete(
        request: ModelRequest,
        onDelta: suspend (ModelStreamDelta) -> Unit,
    ): ModelResponse {
        val toolResult = request.messages.lastOrNull { it.role == AgentRole.TOOL }
        if (toolResult == null) {
            return ModelResponse(
                content = "",
                toolCalls = listOf(
                    ToolCall(
                        id = "demo-call-1",
                        name = "demo_echo",
                        argumentsJson = """{"text":"hello from the DALЁKO harness"}""",
                    ),
                ),
            )
        }
        return ModelResponse("Demo complete. Tool returned: ${toolResult.content}")
    }
}

class DemoTool : Tool {
    override val spec = ToolSpec(
        name = "demo_echo",
        description = "Return the supplied text without touching files or the network.",
        parametersJson = """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}""",
    )

    override suspend fun execute(argumentsJson: String): String = "echo:$argumentsJson"
}

fun demoAgentEngine(): AgentEngine = AgentEngine(
    provider = DemoModelProvider(),
    tools = ToolRegistry(listOf(DemoTool())),
    approval = ApprovalHandler { _, _ -> true },
)
