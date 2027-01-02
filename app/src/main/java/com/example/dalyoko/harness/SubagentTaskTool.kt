package com.example.dalyoko.harness

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Read-only exploration subagent. Runs a fresh AgentEngine in memory without ever
 * persisting child messages or calling TaskCoordinator.start, and never forwards
 * child model deltas into the parent assistant stream.
 */
class SubagentTaskTool(
    private val providerFactory: () -> ModelProvider,
    private val childTools: List<Tool>,
    private val timeoutMs: Long = 180_000L,
    private val onAudit: suspend (String, String, String) -> Unit = { _, _, _ -> },
    private val allowedChildToolNames: () -> Set<String> = { CHILD_TOOL_NAMES },
) : Tool {

    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "Delegate a focused read-only exploration subtask to a subagent that can only list and read workspace files.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "description": {"type": "string", "description": "Short title of the subtask (<=120 chars)"},
                "prompt": {"type": "string", "description": "Detailed instruction for the subagent (<=12000 chars)"},
                "context": {"type": "string", "description": "Optional background context (<=8000 chars)"}
              },
              "required": ["description", "prompt"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.CONTROL,
    )

    override suspend fun execute(argumentsJson: String): String {
        val args = ToolArguments.parseObject(argumentsJson)
        val description = args.string("description")?.trim().orEmpty()
        val prompt = args.string("prompt")?.trim().orEmpty()
        val context = args.string("context")?.trim().orEmpty()
        require(description.isNotEmpty() && description.length <= MAX_DESCRIPTION_CHARS) { "description 不能为空且不超过 120 字" }
        require(prompt.isNotEmpty() && prompt.length <= MAX_PROMPT_CHARS) { "prompt 不能为空且不超过 12000 字" }
        require(context.length <= MAX_CONTEXT_CHARS) { "context 不能超过 8000 字" }

        audit("SUBAGENT", "子代理开始", description)
        val resultJson: String
        try {
            resultJson = try {
                withTimeout(timeoutMs) { runChild(prompt, context) }
            } catch (timeout: TimeoutCancellationException) {
                buildJsonObject {
                    put("summary", "子代理在限定时间内未完成，已停止")
                    put("stopReason", "TIMEOUT")
                    put("steps", 0)
                    put("timedOut", true)
                }.toString()
            }
        } catch (cancel: CancellationException) {
            audit("SUBAGENT", "子代理被取消", description)
            throw cancel
        }
        audit("SUBAGENT", "子代理结束", description)
        return resultJson
    }

    private suspend fun runChild(prompt: String, context: String): String {
        val baseProvider = providerFactory()
        val gatedProvider = object : ModelProvider {
            override suspend fun complete(
                request: ModelRequest,
                onDelta: suspend (ModelStreamDelta) -> Unit,
            ): ModelResponse = MODEL_PERMITS.withPermit {
                val parent = kotlinx.coroutines.currentCoroutineContext()[com.example.dalyoko.data.budget.AttemptContextElement]
                if (parent != null) {
                    withContext(
                        com.example.dalyoko.data.budget.AttemptContextElement(
                            parent.meta.copy(
                                kind = com.example.dalyoko.data.budget.AttemptKinds.SUBAGENT,
                                logicalRequestId = java.util.UUID.randomUUID().toString(),
                                parentAttemptId = parent.meta.logicalRequestId,
                            ),
                        ),
                    ) { baseProvider.complete(request, onDelta = {}) }
                } else {
                    baseProvider.complete(request, onDelta = {})
                }
            }
        }
        val candidateTools = childTools
            .filter { it.spec.name in CHILD_TOOL_NAMES && it.spec.risk == ToolRisk.READ_ONLY }
            .distinctBy { it.spec.name }
        val candidateNames = candidateTools.map { it.spec.name }.toSet()
        val liveAllowedNames: () -> Set<String> = { allowedChildToolNames() }
        val childApproval = ApprovalHandler { _, spec ->
            spec.name in liveAllowedNames() && spec.name in candidateNames && spec.risk == ToolRisk.READ_ONLY
        }
        val systemPrompt = "$SUBAGENT_SYSTEM_MARKER\n你是只读探查子代理。只能使用 files_list 与 files_read 查看工作区文件，" +
            "不要尝试写文件、运行命令或访问网络。完成后用简洁中文给出结论摘要。"
        val userText = buildString {
            append(prompt)
            if (context.isNotEmpty()) append("\n\n补充背景：\n").append(context)
        }
        val engine = AgentEngine(
            gatedProvider,
            ToolRegistry(candidateTools),
            childApproval,
            maxSteps = MAX_CHILD_STEPS,
        )
        val result = engine.run(
            initialMessages = listOf(
                AgentMessage(AgentRole.SYSTEM, systemPrompt),
                AgentMessage(AgentRole.USER, userText),
            ),
            onMessage = {},
            onDelta = {},
            visibleToolNames = {
                val live = liveAllowedNames()
                candidateTools.filter { it.spec.name in live }.map { it.spec.name }.toSet()
            },
        )
        return buildJsonObject {
            put("summary", (result.finalAnswer ?: "子代理未返回文字结论").take(MAX_SUMMARY_CHARS))
            put("stopReason", result.stopReason.name)
            put("steps", result.steps.size)
        }.toString()
    }

    private suspend fun audit(kind: String, title: String, detail: String) {
        runCatching { withContext(NonCancellable) { onAudit(kind, title, detail) } }
    }

    companion object {
        const val TOOL_NAME = "task"
        val CHILD_TOOL_NAMES: Set<String> = setOf("files_list", "files_read")
        const val SUBAGENT_SYSTEM_MARKER = "dalyoko-readonly-subagent"
        const val MAX_DESCRIPTION_CHARS = 120
        const val MAX_PROMPT_CHARS = 12_000
        const val MAX_CONTEXT_CHARS = 8_000
        const val MAX_SUMMARY_CHARS = 8_000
        const val MAX_CHILD_STEPS = 8
        private val MODEL_PERMITS = Semaphore(2)
    }
}
