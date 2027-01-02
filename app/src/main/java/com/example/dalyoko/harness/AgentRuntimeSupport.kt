package com.example.dalyoko.harness

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Lightweight pluggable hooks for AgentEngine (default no-op pass-through).
 * Hooks never bypass ExecutionPolicy, permission checks or ApprovalHandler: beforeTool
 * can only veto a call (returns block reason) and afterTool can only post-process returned text.
 */
interface AgentHook {
    suspend fun beforeModel(messages: List<AgentMessage>, tools: List<ToolSpec>) {}

    /** Non-null return value blocks execution and uses the string as structured error feedback. */
    suspend fun beforeTool(call: ToolCall, spec: ToolSpec, argumentsJson: String): String? = null

    /** Non-null return value replaces tool output text placed into model context (isError results untouched). */
    suspend fun afterTool(call: ToolCall, spec: ToolSpec, result: String, isError: Boolean, durationMs: Long): String? = null

    /** True only when this hook's replacement actually truncates/spills output (not pure redaction or formatting). */
    val truncatesToolOutput: Boolean get() = false

    suspend fun onStop(stopReason: AgentStopReason, steps: List<AgentStep>) {}
}

/**
 * Opt-in oversized tool output spiller: writes full output through [writeSpill] and keeps only head/tail inline.
 * Disabled by default so built-in tool output contracts remain unchanged unless a caller installs it.
 */
class ToolOutputSpillHook(
    private val thresholdChars: Int = 24_000,
    private val inlineBudgetChars: Int = 8_000,
    private val writeSpill: suspend (suggestedName: String, content: String) -> String,
) : AgentHook {
    private val spillSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val instanceTag = java.util.UUID.randomUUID().toString().replace("-", "").take(6)

    override val truncatesToolOutput: Boolean get() = true

    private fun safeToken(raw: String, maxLen: Int, fallback: String): String =
        raw.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(maxLen).ifBlank { fallback }

    private fun shortHash(raw: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    override suspend fun afterTool(call: ToolCall, spec: ToolSpec, result: String, isError: Boolean, durationMs: Long): String? {
        if (isError || result.length <= thresholdChars) return null
        val safeId = safeToken(call.id, 24, "call")
        val safeName = safeToken(spec.name, 32, "tool")
        val uniq = "${shortHash(call.id)}$instanceTag-${spillSeq.incrementAndGet().toString(36)}"
        val path = writeSpill("tool-out-$safeName-$safeId-$uniq.txt", result)
        val headChars = (inlineBudgetChars * 2) / 3
        val tailChars = inlineBudgetChars - headChars
        return buildString {
            append("【超大工具输出已自动保存到外部文件：").append(path).append("】")
            append("原始长度 ").append(result.length).append(" 字符；此处仅保留首尾摘要，需要完整内容请用只读范围读取工具查看该文件。\n")
            append("--- 开头摘要 ---\n").append(result.take(headChars))
            append("\n--- 结尾摘要 ---\n").append(result.takeLast(tailChars))
        }
    }
}

/**
 * Pure stateful doom-loop detector over consecutive failing tool outcomes.
 * Resets on any successful tool execution. Triggers on [maxIdenticalFailures] consecutive identical
 * failures or [maxAlternatingRounds] alternating failure rounds between two distinct calls.
 */
enum class ToolFailureKind {
    NOT_FOUND,
    UNAVAILABLE,
    INVALID_ARGUMENTS,
    USER_DENIED,
    HOOK_REJECTED,
    EXECUTION_FAILED,
}

class ToolDoomLoopDetector(
    private val maxIdenticalFailures: Int = 4,
    private val maxAlternatingRounds: Int = 3,
) {
    private data class Failure(val kind: ToolFailureKind, val sig: String, val sample: String)
    private val failures = ArrayList<Failure>()

    fun recordSuccess() {
        failures.clear()
    }

    fun recordFailure(signature: String, errorSample: String, kind: ToolFailureKind = ToolFailureKind.EXECUTION_FAILED): String? {
        failures.add(Failure(kind, signature, errorSample.take(160)))
        if (failures.size > 32) failures.removeAt(0)

        if (failures.size >= maxIdenticalFailures) {
            val tail = failures.takeLast(maxIdenticalFailures)
            val first = tail.first()
            if (tail.all { it.kind == first.kind && it.sig == first.sig && it.sample == first.sample }) {
                return "同一工具以相同参数连续失败 ${maxIdenticalFailures} 次且错误内容重复，已识别为死循环提前停止（建议更换方法、检查参数或环境）"
            }
        }

        val altLen = maxAlternatingRounds * 2
        if (failures.size >= altLen) {
            val tail = failures.takeLast(altLen)
            val a = tail[0]
            val b = tail[1]
            if (a.sig != b.sig || a.kind != b.kind || a.sample != b.sample) {
                var alternates = true
                for (i in tail.indices step 2) {
                    if (tail[i].kind != a.kind || tail[i].sig != a.sig || tail[i + 1].kind != b.kind || tail[i + 1].sig != b.sig ||
                        tail[i].sample != a.sample || tail[i + 1].sample != b.sample
                    ) {
                        alternates = false
                        break
                    }
                }
                if (alternates) {
                    return "两个工具调用在固定错误之间来回打转 ${maxAlternatingRounds} 轮，已识别为死循环提前停止（建议换一条思路或向用户说明受阻点）"
                }
            }
        }
        return null
    }
}

/** Canonical JSON string with recursively sorted object keys (array order preserved) for stable loop signatures. */
internal fun canonicalToolArgumentsSignature(raw: String): String {
    val text = raw.trim().ifBlank { "{}" }
    return runCatching {
        com.example.dalyoko.data.JsonDepthGuard.ensureWithin(text)
        renderCanonicalJson(Json.parseToJsonElement(text))
    }.getOrDefault(text)
}

private fun renderCanonicalJson(el: JsonElement): String = when (el) {
    is JsonObject -> el.entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}", separator = ",") { (k, v) ->
        JsonPrimitive(k).toString() + ":" + renderCanonicalJson(v)
    }
    is JsonArray -> el.joinToString(prefix = "[", postfix = "]", separator = ",") { renderCanonicalJson(it) }
    is JsonPrimitive -> if (el.isString) el.toString() else canonicalNumberOrLiteral(el)
    else -> el.toString()
}

private fun canonicalNumberOrLiteral(p: JsonPrimitive): String {
    val rawNum = p.content
    if (rawNum == "true" || rawNum == "false" || rawNum == "null") return p.toString()
    val bd = runCatching { java.math.BigDecimal(rawNum) }.getOrNull() ?: return p.toString()
    return bd.stripTrailingZeros().toPlainString()
}
