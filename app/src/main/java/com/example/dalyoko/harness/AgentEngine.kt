package com.example.dalyoko.harness

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

class AgentEngine(
    private val provider: ModelProvider,
    private val tools: ToolRegistry,
    // Fail closed: callers must opt in to tool execution explicitly.
    private val approval: ApprovalHandler = ApprovalHandler { _, _ -> false },
    private val maxSteps: Int = 12,
    private val deniedToolResult: (ToolCall) -> String = { "ERROR: Tool call denied by user." },
) {
    suspend fun run(
        initialMessages: List<AgentMessage>,
        onMessage: suspend (AgentMessage) -> Unit = {},
        onDelta: suspend (ModelStreamDelta) -> Unit = {},
        steerInbox: SteerInbox? = null,
        visibleToolNames: (() -> Set<String>)? = null,
    ): AgentResult {
        val messages = initialMessages.toMutableList()
        val steps = mutableListOf<AgentStep>()
        val unanswered = LinkedHashSet<String>()

        suspend fun emit(msg: AgentMessage) {
            if (msg.role == AgentRole.TOOL) msg.toolCallId?.let { unanswered.remove(it) }
            messages += msg
            onMessage(msg)
        }

        suspend fun emitSteer(batch: List<String>) {
            if (batch.isEmpty()) return
            val merged = batch.joinToString("\n\n")
            steps += AgentStep(AgentStepKind.MODEL, "插入用户插话", merged.take(120))
            emit(AgentMessage(AgentRole.USER, merged))
            steerInbox?.acknowledge(batch)
        }

        fun toolSpecs(): List<ToolSpec> {
            val all = tools.specs()
            val filter = visibleToolNames ?: return all
            val allowedNames = filter()
            return all.filter { it.name in allowedNames }
        }

        var nextKindOverride: String? = null
        suspend fun callModel(req: ModelRequest, kind: String?): ModelResponse {
            val ctx = currentCoroutineContext()[com.example.dalyoko.data.budget.AttemptContextElement]
            return if (ctx != null) {
                withContext(
                    com.example.dalyoko.data.budget.AttemptContextElement(
                        ctx.meta.copy(
                            kind = kind ?: ctx.meta.kind,
                            logicalRequestId = newId(),
                        ),
                    ),
                ) { provider.complete(req, onDelta) }
            } else provider.complete(req, onDelta)
        }

        suspend fun sampleOnce(): ModelResponse? {
            val inbox = steerInbox
            if (inbox == null) {
                val k = nextKindOverride; nextKindOverride = null
                return callModel(ModelRequest(messages.toList(), toolSpecs()), k)
            }
            val pendingBefore = inbox.drain()
            if (pendingBefore.isNotEmpty()) {
                emitSteer(pendingBefore)
                nextKindOverride = com.example.dalyoko.data.budget.AttemptKinds.STEER
                return null
            }
            val kindForCall = nextKindOverride
            nextKindOverride = null
            var steerConsumedBySelection = false
            return coroutineScope {
                val modelDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                    callModel(ModelRequest(messages.toList(), toolSpecs()), kindForCall)
                }
                val steerDeferred = async { inbox.receive() }
                try {
                    when (val chosen = select<Any?> {
                        modelDeferred.onAwait { it }
                        steerDeferred.onAwait { first -> listOf(first) + inbox.drain() }
                    }) {
                        is ModelResponse -> chosen
                        is List<*> -> {
                            steerConsumedBySelection = true
                            modelDeferred.cancelAndJoin()
                            @Suppress("UNCHECKED_CAST")
                            emitSteer(chosen as List<String>)
                            nextKindOverride = com.example.dalyoko.data.budget.AttemptKinds.STEER
                            null
                        }
                        else -> null
                    }
                } finally {
                    modelDeferred.cancel()
                    steerDeferred.cancel()
                    if (!steerConsumedBySelection && steerDeferred.isCompleted && !steerDeferred.isCancelled) {
                        val recovered = runCatching { steerDeferred.getCompleted() }.getOrNull()
                        if (recovered != null) inbox.returnUnackedToFront(recovered)
                    }
                }
            }
        }

        try {
            var modelCalls = 0
            while (modelCalls < maxSteps) {
                currentCoroutineContext().ensureActive()
                val response = try {
                    sampleOnce()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    if (error is com.example.dalyoko.data.budget.BudgetExceededException) throw error
                    val detail = com.example.dalyoko.data.redactSecrets(error.message ?: error.javaClass.simpleName).take(500)
                    steps += AgentStep(AgentStepKind.ERROR, "模型调用失败", detail)
                    return AgentResult(null, steps, AgentStopReason.MODEL_ERROR)
                } ?: continue
                modelCalls++
                currentCoroutineContext().ensureActive()

                steps += AgentStep(
                    AgentStepKind.MODEL,
                    "模型调用 $modelCalls",
                    response.content.ifBlank { response.toolCalls.joinToString { it.name } },
                )

                if (response.finishReason == "length" || response.finishReason == "max_tokens") {
                    steps += AgentStep(AgentStepKind.MODEL, "回答达到输出上限已截断", response.finishReason.orEmpty())
                    if (response.toolCalls.isEmpty()) {
                        emit(
                            AgentMessage(
                                role = AgentRole.ASSISTANT,
                                content = response.content,
                                reasoningContent = response.reasoningContent,
                                usageJson = response.usageJson,
                            ),
                        )
                    } else {
                        emit(
                            AgentMessage(
                                role = AgentRole.ASSISTANT,
                                content = response.content,
                                toolCalls = response.toolCalls,
                                reasoningContent = response.reasoningContent,
                                usageJson = response.usageJson,
                            ),
                        )
                        for (call in response.toolCalls) {
                            emit(AgentMessage(AgentRole.TOOL, CANCELLED_TOOL_RESULT, toolCallId = call.id))
                        }
                    }
                    val leftoverAtTrunc = steerInbox?.drain().orEmpty()
                    return AgentResult(response.content, steps, AgentStopReason.TRUNCATED, leftoverSteers = leftoverAtTrunc)
                }

                if (response.toolCalls.isEmpty()) {
                    val assistant = AgentMessage(
                        role = AgentRole.ASSISTANT,
                        content = response.content,
                        reasoningContent = response.reasoningContent,
                        usageJson = response.usageJson,
                    )
                    emit(assistant)
                    val lateSteer = steerInbox?.drain().orEmpty()
                    if (lateSteer.isNotEmpty() && modelCalls < maxSteps) {
                        emitSteer(lateSteer)
                        nextKindOverride = com.example.dalyoko.data.budget.AttemptKinds.STEER
                        continue
                    }
                    steps += AgentStep(AgentStepKind.FINAL, "最终回答", response.content)
                    return AgentResult(response.content, steps, AgentStopReason.COMPLETED, leftoverSteers = lateSteer)
                }

                val assistant = AgentMessage(
                    role = AgentRole.ASSISTANT,
                    content = response.content,
                    toolCalls = response.toolCalls,
                    reasoningContent = response.reasoningContent,
                    usageJson = response.usageJson,
                )
                emit(assistant)
                unanswered += response.toolCalls.map { it.id }

                for (call in response.toolCalls) {
                    currentCoroutineContext().ensureActive()
                    val tool = tools.find(call.name)
                    val visible = visibleToolNames?.let { call.name in it() } ?: true
                    if (tool == null || !visible) {
                        val reason = if (tool == null) "Tool not found: ${call.name}" else "Tool unavailable in current permission mode: ${call.name}"
                        steps += AgentStep(AgentStepKind.ERROR, "工具不可用", call.name)
                        emit(AgentMessage(AgentRole.TOOL, "ERROR: $reason", toolCallId = call.id))
                        continue
                    }

                    steps += AgentStep(AgentStepKind.TOOL_CALL, "调用工具 ${tool.spec.name}", call.argumentsJson)
                    if (!approval.approve(call, tool.spec)) {
                        steps += AgentStep(AgentStepKind.APPROVAL, "审批拒绝", tool.spec.name)
                        emit(AgentMessage(AgentRole.TOOL, deniedToolResult(call), toolCallId = call.id))
                        continue
                    }
                    currentCoroutineContext().ensureActive()
                    steps += AgentStep(AgentStepKind.APPROVAL, "审批通过", tool.spec.name)

                    val result = try {
                        tool.execute(call.argumentsJson)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        val detail = error.message ?: "未知错误"
                        steps += AgentStep(AgentStepKind.ERROR, "工具执行失败", detail)
                        emit(AgentMessage(AgentRole.TOOL, "ERROR: Tool execution failed: $detail", toolCallId = call.id))
                        steps += AgentStep(AgentStepKind.TOOL_RESULT, "工具错误 ${tool.spec.name}", detail)
                        continue
                    }
                    // A persistence error after a successful side effect must abort the turn, not trigger a retry.
                    emit(AgentMessage(AgentRole.TOOL, result, toolCallId = call.id))
                    steps += AgentStep(AgentStepKind.TOOL_RESULT, "工具结果 ${tool.spec.name}", result)
                }
            }

            steps += AgentStep(AgentStepKind.ERROR, "达到最大模型调用次数", maxSteps.toString())
            val leftoverAtMax = steerInbox?.drain().orEmpty()
            return AgentResult(null, steps, AgentStopReason.MAX_STEPS, leftoverSteers = leftoverAtMax)
        } catch (cancel: CancellationException) {
            // Keep tool_calls and role=tool strictly paired even when the turn is aborted mid-batch.
            withContext(NonCancellable) {
                for (id in unanswered.toList()) {
                    val pending = AgentMessage(
                        role = AgentRole.TOOL,
                        content = CANCELLED_TOOL_RESULT,
                        toolCallId = id,
                    )
                    unanswered.remove(id)
                    messages += pending
                    onMessage(pending)
                }
            }
            throw cancel
        } finally {
            steerInbox?.close()
        }
    }

    companion object {
        const val CANCELLED_TOOL_RESULT = "ERROR: Tool execution cancelled before completion (turn interrupted)."
    }
}
