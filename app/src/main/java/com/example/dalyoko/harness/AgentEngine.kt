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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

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

        var lastFailedToolPersistId: String? = null
        var lastFailedToolPersistClientId: String? = null

        suspend fun emit(msg: AgentMessage) {
            val withId = if (msg.clientMessageId != null) msg else msg.copy(clientMessageId = newId())
            try {
                onMessage(withId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (msg.role == AgentRole.TOOL) {
                    lastFailedToolPersistId = msg.toolCallId
                    lastFailedToolPersistClientId = withId.clientMessageId
                }
                throw e
            }
            if (withId.role == AgentRole.TOOL) withId.toolCallId?.let { unanswered.remove(it) }
            messages += msg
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

        suspend fun recoverUnanswered(cause: Throwable, ids: List<String>, clientIds: Map<String, String> = emptyMap()) {
            withContext(NonCancellable) {
                for (id in ids) {
                    val pending = AgentMessage(
                        role = AgentRole.TOOL,
                        content = CANCELLED_TOOL_RESULT,
                        toolCallId = id,
                        toolIsError = true,
                        clientMessageId = clientIds[id] ?: newId(),
                    )
                    var persistedOk = false
                    var lastFailure: Exception? = null
                    repeat(3) {
                        if (!persistedOk) {
                            try {
                                onMessage(pending)
                                persistedOk = true
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                lastFailure = e
                            }
                        }
                    }
                    if (persistedOk) {
                        unanswered.remove(id)
                        messages += pending
                    } else {
                        val detail = (lastFailure?.message ?: "未知错误").take(200)
                        steps += AgentStep(AgentStepKind.ERROR, "中断取消结果落库失败（已重试3次）", "toolCallId=$id: $detail")
                        val failure = lastFailure
                        if (failure != null && failure !== cause) cause.addSuppressed(failure)
                    }
                }
            }
        }

        try {
            var modelCalls = 0
            fun recordNonExecLoopFailure(kind: ToolFailureKind, toolName: String, rawArgs: String, sample: String): String? =
                doomLoop.recordFailure("${kind.name}:$toolName\n${canonicalToolArgumentsSignature(rawArgs)}", sample, kind)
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
                        val kind = if (tool == null) ToolFailureKind.NOT_FOUND else ToolFailureKind.UNAVAILABLE
                        val loopReason = recordNonExecLoopFailure(kind, call.name, call.argumentsJson, reason)
                        if (loopReason != null && doomHaltReason == null) doomHaltReason = loopReason
                        steps += AgentStep(AgentStepKind.ERROR, "工具不可用", call.name)
                        emit(AgentMessage(AgentRole.TOOL, "ERROR: $reason", toolCallId = call.id, toolIsError = true))
                        if (doomHaltReason != null) break
                        continue
                    }

                    val argValidationError = validateToolCallArguments(call, tool.spec)
                    if (argValidationError != null) {
                        val loopReason = recordNonExecLoopFailure(ToolFailureKind.INVALID_ARGUMENTS, call.name, call.argumentsJson, argValidationError)
                        if (loopReason != null && doomHaltReason == null) doomHaltReason = loopReason
                        steps += AgentStep(AgentStepKind.ERROR, "工具参数非法已拒绝执行", "${call.name}: $argValidationError")
                        emit(AgentMessage(AgentRole.TOOL, "ERROR: Invalid tool arguments (tool NOT executed): $argValidationError", toolCallId = call.id, toolIsError = true))
                        if (doomHaltReason != null) break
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
                        val loopReason = recordNonExecLoopFailure(ToolFailureKind.HOOK_REJECTED, call.name, call.argumentsJson, hookBlockReason)
                        if (loopReason != null && doomHaltReason == null) doomHaltReason = loopReason
                        steps += AgentStep(AgentStepKind.ERROR, "工具被扩展钩子拦截", hookBlockReason)
                        emit(AgentMessage(AgentRole.TOOL, "ERROR: Tool call blocked by extension hook (NOT executed): $hookBlockReason", toolCallId = call.id, toolIsError = true))
                        if (doomHaltReason != null) break
                        continue
                    }

                    steps += AgentStep(AgentStepKind.TOOL_CALL, "调用工具 ${tool.spec.name}", call.argumentsJson)
                    if (!approval.approve(call, tool.spec)) {
                        val loopReason = recordNonExecLoopFailure(ToolFailureKind.USER_DENIED, call.name, call.argumentsJson, "USER_DENIED")
                        if (loopReason != null && doomHaltReason == null) doomHaltReason = loopReason
                        steps += AgentStep(AgentStepKind.APPROVAL, "审批拒绝", tool.spec.name)
                        emit(AgentMessage(AgentRole.TOOL, deniedToolResult(call), toolCallId = call.id, toolIsError = true))
                        if (doomHaltReason != null) break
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
                        if (error is com.example.dalyoko.data.budget.BudgetExceededException) throw error
                        val detail = error.message ?: "未知错误"
                        val errMs = (System.currentTimeMillis() - toolStartMs).coerceAtLeast(0L)
                        val loopReason = doomLoop.recordFailure("EXECUTION_FAILED:${tool.spec.name}\n${canonicalToolArgumentsSignature(call.argumentsJson)}", detail, ToolFailureKind.EXECUTION_FAILED)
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
                    var outputTruncated = false
                    for (h in hooks) {
                        val replaced = runCatching { h.afterTool(call, tool.spec, finalResult, false, okMs) }.getOrNull()
                        if (replaced != null) {
                            finalResult = replaced
                            if (h.truncatesToolOutput) outputTruncated = true
                        }
                    }
                    emit(AgentMessage(AgentRole.TOOL, finalResult, toolCallId = call.id, toolIsError = false, toolDurationMs = okMs, toolTruncated = outputTruncated))
                    steps += AgentStep(AgentStepKind.TOOL_RESULT, "工具结果 ${tool.spec.name}", finalResult)
                }
                val haltReason = doomHaltReason
                if (haltReason != null) {
                    for (pendingId in unanswered.toList()) {
                        emit(AgentMessage(AgentRole.TOOL, CANCELLED_TOOL_RESULT, toolCallId = pendingId, toolIsError = true))
                    }
                    steps += AgentStep(AgentStepKind.ERROR, "检测到重复失败死循环", haltReason)
                    val leftoverLoop = steerInbox?.drain().orEmpty()
                    return finish(AgentResult(null, steps, AgentStopReason.TOOL_ERROR, leftoverSteers = leftoverLoop))
                }
            }

            steps += AgentStep(AgentStepKind.ERROR, "达到最大模型调用次数", maxSteps.toString())
            val leftoverAtMax = steerInbox?.drain().orEmpty()
            return finish(AgentResult(null, steps, AgentStopReason.MAX_STEPS, leftoverSteers = leftoverAtMax))
        } catch (be: com.example.dalyoko.data.budget.BudgetExceededException) {
            // Budget exhaustion must stop the loop (same as model-call budget abort) while keeping tool_calls paired.
            recoverUnanswered(be, unanswered.toList())
            throw be
        } catch (cancel: CancellationException) {
            // Keep tool_calls and role=tool strictly paired even when the turn is aborted mid-batch.
            recoverUnanswered(cancel, unanswered.toList())
            throw cancel
        } catch (error: Exception) {
            // Persistence failure after tool side effects aborts the batch; pair remaining dangling sibling tool calls
            // without re-executing tools or swallowing the original persistence error.
            val failedId = lastFailedToolPersistId
            val failedClientId = lastFailedToolPersistClientId
            val pendingIds = unanswered.toList()
            val targets = if (failedId != null && pendingIds.isNotEmpty() && pendingIds.all { it == failedId }) emptyList() else pendingIds
            val clientIds = if (failedId != null && failedClientId != null && failedId in targets) {
                mapOf(failedId to failedClientId)
            } else emptyMap()
            recoverUnanswered(error, targets, clientIds)
            throw error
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
    }.getOrNull() ?: return "工具参数 Schema 配置损坏，已拒绝执行该工具（fail-closed）"

    val props = schema["properties"] as? JsonObject
    val reqArr = schema["required"] as? kotlinx.serialization.json.JsonArray
    if (reqArr != null) {
        for (el in reqArr) {
            val prim = el as? kotlinx.serialization.json.JsonPrimitive ?: continue
            val r = if (prim.isString) prim.content else continue
            if (!obj.containsKey(r)) {
                return "缺少必填参数 $r"
            }
        }
    }

    if (schemaRejectsAdditionalProperties(schema)) {
        val unknown = obj.keys.filter { props == null || it !in props }
        if (unknown.isNotEmpty()) return "包含未定义的参数：${unknown.joinToString("、")}（不符合 additionalProperties=false 约束）"
    } else {
        val addSchema = schema["additionalProperties"] as? JsonObject
        if (addSchema != null) {
            for (k in obj.keys) {
                if (props == null || k !in props) {
                    val subErr = validateSchemaValue(obj[k] ?: JsonNull, addSchema, k)
                    if (subErr != null) return subErr
                }
            }
        }
    }
    if (props != null) {
        for ((name, schEl) in props) {
            if (!obj.containsKey(name)) continue
            val schObj = schEl as? JsonObject ?: continue
            val err = validateSchemaValue(obj[name] ?: JsonNull, schObj, name)
            if (err != null) return err
        }
    }
    return null
}

private fun schemaRejectsAdditionalProperties(sch: JsonObject): Boolean =
    (sch["additionalProperties"] as? JsonPrimitive)?.let { !it.isString && it.content == "false" } == true

private fun schemaAllowsNull(sch: JsonObject): Boolean {
    val t = sch["type"]
    if (t is JsonPrimitive && t.content == "null") return true
    if (t is JsonArray && t.any { (it as? JsonPrimitive)?.content == "null" }) return true
    if ((sch["nullable"] as? JsonPrimitive)?.let { !it.isString && it.content == "true" } == true) return true
    return false
}

private fun typeLabelOf(sch: JsonObject): String {
    val t = sch["type"]
    return when (t) {
        is JsonPrimitive -> t.content
        is JsonArray -> t.joinToString("/") { (it as? JsonPrimitive)?.content.orEmpty() }
        else -> "非 null"
    }
}

private fun validateSchemaValue(v: JsonElement, sch: JsonObject, path: String): String? {
    val label = if (path.isBlank()) "参数" else "参数 $path"
    val enumArr = sch["enum"] as? JsonArray
    if (v is JsonNull) {
        if (!schemaAllowsNull(sch) || (enumArr != null && enumArr.none { it is JsonNull })) {
            return "$label 不允许为 null（schema 类型应为 ${typeLabelOf(sch)}）"
        }
        return null
    }

    val t = sch["type"]
    when (t) {
        is JsonPrimitive -> if (t.isString) {
            if (t.content == "null" || !matchesBasicJsonType(v, t.content)) {
                return "$label 类型应为 ${t.content}"
            }
        }
        is JsonArray -> {
            val allowed = t.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            val nonNullTypes = allowed.filter { it != "null" }
            if (allowed.isNotEmpty() && (nonNullTypes.isEmpty() || nonNullTypes.none { matchesBasicJsonType(v, it) })) {
                return "$label 类型应为 ${allowed.joinToString("/")}"
            }
        }
        else -> Unit
    }

    if (enumArr != null && enumArr.none { jsonSchemaEnumEquals(v, it) }) return "$label 取值不在允许的枚举范围内"

    if (v is JsonPrimitive && v.isString) {
        val minL = sch["minLength"]?.let { (it as? JsonPrimitive)?.intOrNull }
        val maxL = sch["maxLength"]?.let { (it as? JsonPrimitive)?.intOrNull }
        val cpLen = v.content.codePointCount(0, v.content.length)
        if (minL != null && cpLen < minL) return "$label 长度小于最小允许长度 $minL"
        if (maxL != null && cpLen > maxL) return "$label 长度大于最大允许长度 $maxL"
    }
    if (v is JsonPrimitive && !v.isString) {
        val num = runCatching { java.math.BigDecimal(v.content) }.getOrNull()
        val minV = (sch["minimum"] as? JsonPrimitive)?.takeIf { !it.isString }?.let { p -> runCatching { java.math.BigDecimal(p.content) }.getOrNull() }
        val maxV = (sch["maximum"] as? JsonPrimitive)?.takeIf { !it.isString }?.let { p -> runCatching { java.math.BigDecimal(p.content) }.getOrNull() }
        if (num != null && minV != null && num < minV) return "$label 数值小于最小允许值 $minV"
        if (num != null && maxV != null && num > maxV) return "$label 数值大于最大允许值 $maxV"
    }

    if (v is JsonObject) {
        val req = sch["required"] as? JsonArray
        if (req != null) {
            for (el in req) {
                val rk = (el as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                if (!v.containsKey(rk)) return "缺少必填参数 ${if (path.isBlank()) rk else "$path.$rk"}"
            }
        }
        val childProps = sch["properties"] as? JsonObject
        if (schemaRejectsAdditionalProperties(sch)) {
            val unknown = v.keys.filter { childProps == null || it !in childProps }
            if (unknown.isNotEmpty()) return "$label 包含未定义的参数：${unknown.joinToString("、")}"
        } else {
            val childAddSch = sch["additionalProperties"] as? JsonObject
            if (childAddSch != null) {
                for (k in v.keys) {
                    if (childProps == null || k !in childProps) {
                        val extraPath = if (path.isBlank()) k else "$path.$k"
                        val addErr = validateSchemaValue(v[k] ?: JsonNull, childAddSch, extraPath)
                        if (addErr != null) return addErr
                    }
                }
            }
        }
        if (childProps != null) {
            for ((k, subEl) in childProps) {
                if (!v.containsKey(k)) continue
                val subSch = subEl as? JsonObject ?: continue
                val childPath = if (path.isBlank()) k else "$path.$k"
                val subErr = validateSchemaValue(v[k] ?: JsonNull, subSch, childPath)
                if (subErr != null) return subErr
            }
        }
    }

    if (v is JsonArray) {
        val itemSch = sch["items"] as? JsonObject
        if (itemSch != null) {
            for ((i, item) in v.withIndex()) {
                val err = validateSchemaValue(item, itemSch, "$path[$i]")
                if (err != null) return err
            }
        }
    }
    return null
}

private fun matchesBasicJsonType(v: kotlinx.serialization.json.JsonElement, type: String): Boolean = when (type) {
    "string" -> v is kotlinx.serialization.json.JsonPrimitive && v.isString
    "integer" -> v is kotlinx.serialization.json.JsonPrimitive && !v.isString && runCatching { java.math.BigDecimal(v.content).toBigIntegerExact() }.isSuccess
    "number" -> v is kotlinx.serialization.json.JsonPrimitive && !v.isString && v.content.toDoubleOrNull() != null
    "boolean" -> v is kotlinx.serialization.json.JsonPrimitive && !v.isString && (v.content == "true" || v.content == "false")
    "object" -> v is kotlinx.serialization.json.JsonObject
    "array" -> v is kotlinx.serialization.json.JsonArray
    else -> true
}

private fun jsonSchemaEnumEquals(a: JsonElement, b: JsonElement): Boolean {
    if (a is JsonPrimitive && b is JsonPrimitive && !a.isString && !b.isString) {
        val aNum = runCatching { java.math.BigDecimal(a.content) }.getOrNull()
        val bNum = runCatching { java.math.BigDecimal(b.content) }.getOrNull()
        if (aNum != null && bNum != null) return aNum.compareTo(bNum) == 0
    }
    return a == b
}
