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
    private val hooks: List<AgentHook> = emptyList(),
) {
    suspend fun run(
        initialMessages: List<AgentMessage>,
        allowEmptyFinalResponse: Boolean = false,
        onMessage: suspend (AgentMessage) -> Unit = {},
        onDelta: suspend (ModelStreamDelta) -> Unit = {},
        steerInbox: SteerInbox? = null,
        visibleToolNames: (() -> Set<String>)? = null,
    ): AgentResult {
        val messages = initialMessages.toMutableList()
        val steps = mutableListOf<AgentStep>()
        val unanswered = LinkedHashSet<String>()
        val doomLoop = ToolDoomLoopDetector()

        suspend fun finish(res: AgentResult): AgentResult {
            hooks.forEach { h -> runCatching { h.onStop(res.stopReason, res.steps) } }
            return res
        }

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
            hooks.forEach { h -> runCatching { h.beforeModel(req.messages, req.tools) } }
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
                    return finish(AgentResult(null, steps, AgentStopReason.MODEL_ERROR))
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
                    return finish(AgentResult(response.content, steps, AgentStopReason.TRUNCATED, leftoverSteers = leftoverAtTrunc))
                }

                if (response.toolCalls.isEmpty()) {
                    if (response.content.isBlank() && !allowEmptyFinalResponse) {
                        steps += AgentStep(
                            AgentStepKind.ERROR,
                            "模型空响应（未生成最终正文）",
                            "服务商流式结束但未返回有效助手正文（可能仅含结束标记、usage 或推理片段），未记为成功完成，后续自动队列将暂停，真实费用记录已保留",
                        )
                        val lateSteerEmpty = steerInbox?.drain().orEmpty()
                        return finish(AgentResult(null, steps, AgentStopReason.EMPTY_RESPONSE, leftoverSteers = lateSteerEmpty))
                    }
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
                    return finish(AgentResult(response.content, steps, AgentStopReason.COMPLETED, leftoverSteers = lateSteer))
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

                var doomHaltReason: String? = null
                for (call in response.toolCalls) {
                    currentCoroutineContext().ensureActive()
                    val tool = tools.find(call.name)
                    val visible = visibleToolNames?.let { call.name in it() } ?: true
                    if (tool == null || !visible) {
                        val reason = if (tool == null) "Tool not found: ${call.name}" else "Tool unavailable in current permission mode: ${call.name}"
                        steps += AgentStep(AgentStepKind.ERROR, "工具不可用", call.name)
                        emit(AgentMessage(AgentRole.TOOL, "ERROR: $reason", toolCallId = call.id, toolIsError = true))
                        continue
                    }

                    val argValidationError = validateToolCallArguments(call, tool.spec)
                    if (argValidationError != null) {
                        steps += AgentStep(AgentStepKind.ERROR, "工具参数非法已拒绝执行", "${call.name}: $argValidationError")
                        emit(AgentMessage(AgentRole.TOOL, "ERROR: Invalid tool arguments (tool NOT executed): $argValidationError", toolCallId = call.id, toolIsError = true))
                        continue
                    }

                    var hookBlockReason: String? = null
                    for (h in hooks) {
                        val r = runCatching { h.beforeTool(call, tool.spec, call.argumentsJson) }.getOrNull()
                        if (r != null) {
                            hookBlockReason = r
                            break
                        }
                    }
                    if (hookBlockReason != null) {
                        steps += AgentStep(AgentStepKind.ERROR, "工具被扩展钩子拦截", hookBlockReason)
                        emit(AgentMessage(AgentRole.TOOL, "ERROR: Tool call blocked by extension hook (NOT executed): $hookBlockReason", toolCallId = call.id, toolIsError = true))
                        continue
                    }

                    steps += AgentStep(AgentStepKind.TOOL_CALL, "调用工具 ${tool.spec.name}", call.argumentsJson)
                    if (!approval.approve(call, tool.spec)) {
                        steps += AgentStep(AgentStepKind.APPROVAL, "审批拒绝", tool.spec.name)
                        emit(AgentMessage(AgentRole.TOOL, deniedToolResult(call), toolCallId = call.id, toolIsError = true))
                        continue
                    }
                    currentCoroutineContext().ensureActive()
                    steps += AgentStep(AgentStepKind.APPROVAL, "审批通过", tool.spec.name)

                    val toolStartMs = System.currentTimeMillis()
                    val result = try {
                        tool.execute(call.argumentsJson)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        val detail = error.message ?: "未知错误"
                        val errMs = (System.currentTimeMillis() - toolStartMs).coerceAtLeast(0L)
                        val loopReason = doomLoop.recordFailure("${tool.spec.name}\n${call.argumentsJson.trim()}", detail)
                        if (loopReason != null && doomHaltReason == null) doomHaltReason = loopReason
                        steps += AgentStep(AgentStepKind.ERROR, "工具执行失败", detail)
                        emit(AgentMessage(AgentRole.TOOL, "ERROR: Tool execution failed: $detail", toolCallId = call.id, toolIsError = true, toolDurationMs = errMs))
                        steps += AgentStep(AgentStepKind.TOOL_RESULT, "工具错误 ${tool.spec.name}", detail)
                        if (doomHaltReason != null) break
                        continue
                    }
                    // A persistence error after a successful side effect must abort the turn, not trigger a retry.
                    val okMs = (System.currentTimeMillis() - toolStartMs).coerceAtLeast(0L)
                    doomLoop.recordSuccess()
                    var finalResult = result
                    for (h in hooks) {
                        val replaced = runCatching { h.afterTool(call, tool.spec, finalResult, false, okMs) }.getOrNull()
                        if (replaced != null) finalResult = replaced
                    }
                    emit(AgentMessage(AgentRole.TOOL, finalResult, toolCallId = call.id, toolIsError = false, toolDurationMs = okMs, toolTruncated = finalResult != result))
                    steps += AgentStep(AgentStepKind.TOOL_RESULT, "工具结果 ${tool.spec.name}", finalResult)
                }
                if (doomHaltReason != null) {
                    for (pendingId in unanswered.toList()) {
                        emit(AgentMessage(AgentRole.TOOL, CANCELLED_TOOL_RESULT, toolCallId = pendingId, toolIsError = true))
                    }
                    steps += AgentStep(AgentStepKind.ERROR, "检测到重复失败死循环", doomHaltReason!!)
                    val leftoverLoop = steerInbox?.drain().orEmpty()
                    return finish(AgentResult(null, steps, AgentStopReason.TOOL_ERROR, leftoverSteers = leftoverLoop))
                }
            }

            steps += AgentStep(AgentStepKind.ERROR, "达到最大模型调用次数", maxSteps.toString())
            val leftoverAtMax = steerInbox?.drain().orEmpty()
            return finish(AgentResult(null, steps, AgentStopReason.MAX_STEPS, leftoverSteers = leftoverAtMax))
        } catch (cancel: CancellationException) {
            // Keep tool_calls and role=tool strictly paired even when the turn is aborted mid-batch.
            withContext(NonCancellable) {
                for (id in unanswered.toList()) {
                    val pending = AgentMessage(
                        role = AgentRole.TOOL,
                        content = CANCELLED_TOOL_RESULT,
                        toolCallId = id,
                        toolIsError = true,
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

internal fun validateToolCallArguments(call: ToolCall, spec: ToolSpec): String? {
    call.argumentsError?.let { return it }
    val raw = call.argumentsJson.trim().ifBlank { "{}" }
    val obj = try {
        kotlinx.serialization.json.Json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonObject
    } catch (_: Exception) {
        null
    } ?: return "参数必须是合法 JSON 对象"

    val schema = runCatching {
        kotlinx.serialization.json.Json.parseToJsonElement(spec.parametersJson) as? kotlinx.serialization.json.JsonObject
    }.getOrNull() ?: return null

    val reqArr = schema["required"] as? kotlinx.serialization.json.JsonArray
    if (reqArr != null) {
        for (el in reqArr) {
            val prim = el as? kotlinx.serialization.json.JsonPrimitive ?: continue
            val r = if (prim.isString) prim.content else continue
            if (!obj.containsKey(r) || obj[r] is kotlinx.serialization.json.JsonNull) {
                return "缺少必填参数 $r"
            }
        }
    }

    val props = schema["properties"] as? kotlinx.serialization.json.JsonObject
    if (props != null) {
        for ((name, schEl) in props) {
            val v = obj[name]
            if (v == null || v is kotlinx.serialization.json.JsonNull) continue
            val schObj = schEl as? kotlinx.serialization.json.JsonObject ?: continue
            val typeEl = schObj["type"] as? kotlinx.serialization.json.JsonPrimitive ?: continue
            if (!typeEl.isString) continue
            val t = typeEl.content
            if (!matchesBasicJsonType(v, t)) return "参数 $name 类型应为 $t"
        }
    }
    return null
}

private fun matchesBasicJsonType(v: kotlinx.serialization.json.JsonElement, type: String): Boolean = when (type) {
    "string" -> v is kotlinx.serialization.json.JsonPrimitive && v.isString
    "integer" -> v is kotlinx.serialization.json.JsonPrimitive && !v.isString && v.content.toLongOrNull() != null
    "number" -> v is kotlinx.serialization.json.JsonPrimitive && !v.isString && v.content.toDoubleOrNull() != null
    "boolean" -> v is kotlinx.serialization.json.JsonPrimitive && !v.isString && (v.content == "true" || v.content == "false")
    "object" -> v is kotlinx.serialization.json.JsonObject
    "array" -> v is kotlinx.serialization.json.JsonArray
    else -> true
}
