package com.example.dalyoko.data.budget

import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.ToolSpec
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

const val MICROS_PER_YUAN = 1_000_000L

object AttemptKinds {
    const val MAIN = "MAIN"
    const val SUBAGENT = "SUBAGENT"
    const val SUMMARY = "SUMMARY"
    const val PREWARM = "PREWARM"
    const val STEER = "STEER"
    const val COMPAT_RETRY = "COMPAT_RETRY"
    const val SETTINGS_TEST = "SETTINGS_TEST"

    val ALL = listOf(MAIN, SUBAGENT, SUMMARY, PREWARM, STEER, COMPAT_RETRY, SETTINGS_TEST)
}

object SettlementStates {
    const val RESERVED = "RESERVED"
    const val SETTLED = "SETTLED"
    const val PENDING_REVIEW = "PENDING_REVIEW"
    const val RELEASED = "RELEASED"
}

object PricingStatuses {
    const val PRICED = "PRICED"
    const val UNPRICED = "UNPRICED"
}

object ReservationStatuses {
    const val ACTIVE = "ACTIVE"
    const val CONSUMED = "CONSUMED"
    const val RELEASED = "RELEASED"
}

@Serializable
data class PriceRule(
    val ruleId: String,
    val providerMatch: String,
    val modelPattern: String,
    val currency: String = "CNY",
    val effectiveFrom: String = "2024-01-01",
    val cacheHitMicrosPerMillion: Long = 0L,
    val cacheMissMicrosPerMillion: Long = 0L,
    val cacheWriteMicrosPerMillion: Long = 0L,
    val outputMicrosPerMillion: Long = 0L,
    val fxRateToCny: String = "1",
    val fxSource: String = "人民币原币",
    val fxDate: String = "2024-01-01",
    val isCustom: Boolean = false,
) {
    fun matchesModel(model: String): Boolean =
        if (modelPattern.endsWith("*")) model.startsWith(modelPattern.dropLast(1), ignoreCase = true)
        else model.equals(modelPattern, ignoreCase = true)

    fun providerScore(providerProfileId: String, host: String, providerType: String): Int = when {
        providerMatch.equals(providerProfileId, ignoreCase = true) -> 4
        host.isNotBlank() && providerMatch.equals(host, ignoreCase = true) -> 3
        host.isNotBlank() && providerMatch.contains('.') && host.endsWith(".$providerMatch", ignoreCase = true) -> 2
        providerType.isNotBlank() && providerMatch.equals(providerType, ignoreCase = true) -> 1
        else -> 0
    }
}

class PriceCatalog(
    private val customRules: List<PriceRule> = emptyList(),
    private val usdToCnyRate: String = DEFAULT_USD_TO_CNY,
    private val fxDate: String = "2026-12-26",
    private val builtinRules: List<PriceRule> = defaultBuiltinRules(),
) {
    fun match(providerProfileId: String, host: String, providerType: String, model: String, dayKey: String): PriceRule? {
        return (customRules + builtinRules)
            .filter { it.effectiveFrom <= dayKey && it.matchesModel(model) }
            .map { it to it.providerScore(providerProfileId, host, providerType) }
            .filter { it.second > 0 }
            .maxWithOrNull(
                compareBy<Pair<PriceRule, Int>>(
                    { if (it.first.isCustom) 1 else 0 },
                    { it.second },
                    { if (!it.first.modelPattern.endsWith("*")) 1 else 0 },
                    { it.first.effectiveFrom },
                    { it.first.ruleId },
                ),
            )?.first?.let { rule ->
                if (rule.currency.uppercase() != "CNY" && !rule.isCustom) {
                    rule.copy(fxRateToCny = usdToCnyRate, fxDate = fxDate)
                } else rule
            }
    }

    companion object {
        const val DEFAULT_USD_TO_CNY = "7.20"
        const val BUILTIN_FX_SOURCE = "本地参考汇率（非实时牌价，可在设置修改）"

        fun defaultBuiltinRules(): List<PriceRule> = listOf(
            PriceRule(
                ruleId = "builtin-deepseek-reference-v1",
                providerMatch = "api.deepseek.com",
                modelPattern = "deepseek*",
                currency = "CNY",
                effectiveFrom = "2024-01-01",
                cacheHitMicrosPerMillion = 500_000L,
                cacheMissMicrosPerMillion = 2_000_000L,
                cacheWriteMicrosPerMillion = 2_000_000L,
                outputMicrosPerMillion = 3_000_000L,
                fxRateToCny = "1",
                fxSource = "人民币原币",
                fxDate = "2024-01-01",
            ),
            PriceRule(
                ruleId = "builtin-anthropic-reference-v1",
                providerMatch = "api.anthropic.com",
                modelPattern = "claude*",
                currency = "USD",
                effectiveFrom = "2024-01-01",
                cacheHitMicrosPerMillion = 300_000L,
                cacheMissMicrosPerMillion = 3_000_000L,
                cacheWriteMicrosPerMillion = 3_750_000L,
                outputMicrosPerMillion = 15_000_000L,
                fxRateToCny = DEFAULT_USD_TO_CNY,
                fxSource = BUILTIN_FX_SOURCE,
                fxDate = "2024-01-01",
            ),
        )
    }
}

data class ParsedUsage(
    val cacheHitTokens: Long,
    val cacheMissTokens: Long,
    val cacheWriteTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long,
) {
    val totalInputTokens: Long get() = cacheHitTokens + cacheMissTokens + cacheWriteTokens
}

object PriceCalculator {
    private val snapshotJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun snapshotJson(rule: PriceRule): String = snapshotJson.encodeToString(rule)

    fun parseSnapshot(raw: String?): PriceRule? {
        if (raw.isNullOrBlank()) return null
        return runCatching { snapshotJson.decodeFromString<PriceRule>(raw) }.getOrNull()
    }

    private fun componentMicros(tokens: Long, microsPerMillion: Long): BigDecimal =
        BigDecimal.valueOf(tokens).multiply(BigDecimal.valueOf(microsPerMillion))
            .divide(BigDecimal(1_000_000L), 12, RoundingMode.HALF_UP)

    fun originalMicros(rule: PriceRule, usage: ParsedUsage): Long {
        val sum = componentMicros(usage.cacheHitTokens, rule.cacheHitMicrosPerMillion) +
            componentMicros(usage.cacheMissTokens, rule.cacheMissMicrosPerMillion) +
            componentMicros(usage.cacheWriteTokens, rule.cacheWriteMicrosPerMillion) +
            componentMicros(usage.outputTokens, rule.outputMicrosPerMillion)
        return sum.setScale(0, RoundingMode.HALF_UP).longValueExact()
    }

    fun cnyMicros(rule: PriceRule, usage: ParsedUsage): Long {
        val sumOriginal = componentMicros(usage.cacheHitTokens, rule.cacheHitMicrosPerMillion) +
            componentMicros(usage.cacheMissTokens, rule.cacheMissMicrosPerMillion) +
            componentMicros(usage.cacheWriteTokens, rule.cacheWriteMicrosPerMillion) +
            componentMicros(usage.outputTokens, rule.outputMicrosPerMillion)
        val rate = runCatching { BigDecimal(rule.fxRateToCny) }.getOrDefault(BigDecimal.ONE)
        return sumOriginal.multiply(rate).setScale(0, RoundingMode.HALF_UP).longValueExact()
    }

    fun outputCnyMicrosPerToken(rule: PriceRule): BigDecimal {
        val rate = if (rule.currency.uppercase() == "CNY") BigDecimal.ONE else BigDecimal(rule.fxRateToCny)
        return BigDecimal.valueOf(rule.outputMicrosPerMillion).multiply(rate)
            .divide(BigDecimal(1_000_000L), 12, RoundingMode.HALF_UP)
    }

    fun inputUpperCnyMicros(rule: PriceRule, upperInputTokens: Long): Long {
        val rate = if (rule.currency.uppercase() == "CNY") BigDecimal.ONE else BigDecimal(rule.fxRateToCny)
        val maxInputRate = maxOf(rule.cacheMissMicrosPerMillion, rule.cacheHitMicrosPerMillion, rule.cacheWriteMicrosPerMillion)
        val cnyMicros = componentMicros(upperInputTokens, maxInputRate).multiply(rate)
        return cnyMicros.setScale(0, RoundingMode.CEILING).longValueExact()
    }

    fun formatYuan(micros: Long, decimals: Int = 2): String {
        val bd = BigDecimal.valueOf(micros).divide(BigDecimal(MICROS_PER_YUAN), decimals, RoundingMode.HALF_UP)
        return bd.toPlainString()
    }
}

object UsageParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parse(usageJson: String?): ParsedUsage? {
        if (usageJson.isNullOrBlank()) return null
        val obj = runCatching {
            com.example.dalyoko.data.JsonDepthGuard.ensureWithin(usageJson)
            json.parseToJsonElement(usageJson).jsonObject
        }.getOrNull() ?: return null
        return parseObject(obj)
    }

    private val strictTokenKeys = listOf(
        "input_tokens", "prompt_tokens", "output_tokens", "completion_tokens",
        "cache_read_input_tokens", "cache_creation_input_tokens", "prompt_cache_hit_tokens",
        "prompt_cache_miss_tokens", "prompt_cache_write_tokens", "reasoning_tokens", "total_tokens",
    )

    fun parseObject(obj: JsonObject): ParsedUsage? {
        // A missing side is unknown, not an explicit zero (which remains valid).
        if ("input_tokens" !in obj && "prompt_tokens" !in obj) return null
        if ("output_tokens" !in obj && "completion_tokens" !in obj) return null
        // Bug 33: present token keys (and known nested token keys) must be non-negative numbers — never coerce bad/null to 0.
        for (key in strictTokenKeys) {
            if (obj.containsKey(key)) {
                val prim = obj[key] as? kotlinx.serialization.json.JsonPrimitive ?: return null
                if (prim is kotlinx.serialization.json.JsonNull || prim.longOrNull == null || prim.longOrNull!! < 0L) return null
            }
        }
        val ptd = obj["prompt_tokens_details"] as? JsonObject
        if (ptd != null && ptd.containsKey("cached_tokens")) {
            val prim = ptd["cached_tokens"] as? kotlinx.serialization.json.JsonPrimitive ?: return null
            if (prim is kotlinx.serialization.json.JsonNull || prim.longOrNull == null || prim.longOrNull!! < 0L) return null
        }
        val ctd = obj["completion_tokens_details"] as? JsonObject
        if (ctd != null && ctd.containsKey("reasoning_tokens")) {
            val prim = ctd["reasoning_tokens"] as? kotlinx.serialization.json.JsonPrimitive ?: return null
            if (prim is kotlinx.serialization.json.JsonNull || prim.longOrNull == null || prim.longOrNull!! < 0L) return null
        }
        val out = obj.long("completion_tokens") ?: obj.long("output_tokens") ?: return null
        val reasoning = ctd?.long("reasoning_tokens") ?: obj.long("reasoning_tokens") ?: 0L
        if (reasoning > out || (obj.long("output_tokens") ?: out) != out) return null
        val usage = if ("input_tokens" in obj) {
            // Anthropic reports uncached input separately from cache reads and creation.
            val miss = obj.long("input_tokens") ?: return null
            val hit = obj.long("cache_read_input_tokens") ?: 0L
            val write = obj.long("cache_creation_input_tokens") ?: 0L
            if (hit > Long.MAX_VALUE - miss || write > Long.MAX_VALUE - miss - hit) return null
            ParsedUsage(hit, miss, write, out, reasoning)
        } else {
            val total = obj.long("prompt_tokens") ?: return null
            val hit = obj.long("prompt_cache_hit_tokens") ?: ptd?.long("cached_tokens") ?: 0L
            val write = obj.long("prompt_cache_write_tokens") ?: 0L
            if (hit > total || write > total - hit) return null
            val miss = total - hit - write
            if ((obj.long("prompt_cache_miss_tokens") ?: miss) != miss) return null
            if ((ptd?.long("cached_tokens") ?: hit) != hit) return null
            ParsedUsage(hit, miss, write, out, reasoning)
        }
        if (usage.totalInputTokens > Long.MAX_VALUE - out) return null
        val total = usage.totalInputTokens + out
        if ((obj.long("total_tokens") ?: total) != total) return null
        return usage
    }

    private fun JsonObject.long(key: String): Long? =
        this[key]?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() }
}

data class InputEstimate(
    val bodyTokens: Long,
    val toolSpecTokens: Long,
    val attachmentTokens: Long,
    val outputReserveTokens: Long,
    val upperInputTokens: Long,
) {
    fun breakdownJson(): String = buildJsonObject {
        put("bodyTokens", bodyTokens)
        put("toolSpecTokens", toolSpecTokens)
        put("attachmentTokens", attachmentTokens)
        put("outputReserveTokens", outputReserveTokens)
        put("upperInputTokens", upperInputTokens)
        put("cacheAssumption", "预留按0%缓存命中保守估算；展示区间下限假设部分缓存命中")
    }.toString()
}

object InputEstimator {
    // Java/ART UTF-8 encoders replace each unpaired surrogate with '?' (1 byte).
    private const val UNPAIRED_SURROGATE_UTF8_BYTES = 1L

    private fun textTokens(text: String): Long {
        if (text.isEmpty()) return 0L
        var cjk = 0L
        var totalBytes = 0L
        val n = text.length
        var i = 0
        while (i < n) {
            val ch = text[i]
            when {
                ch.code < 0x80 -> {
                    totalBytes += 1L
                    i++
                }
                ch.code < 0x800 -> {
                    totalBytes += 2L
                    i++
                }
                ch.isHighSurrogate() && i + 1 < n && text[i + 1].isLowSurrogate() -> {
                    totalBytes += 4L
                    i += 2
                }
                ch.isSurrogate() -> {
                    totalBytes += UNPAIRED_SURROGATE_UTF8_BYTES
                    i++
                }
                else -> {
                    totalBytes += 3L
                    if (ch.code in 0x2E80..0x9FFF || ch.code in 0x3000..0x303F || ch.code in 0xFF00..0xFFEF) cjk++
                    i++
                }
            }
        }
        val nonCjkBytes = (totalBytes - cjk * 3L).coerceAtLeast(0L)
        return cjk * 2L + nonCjkBytes / 2L
    }

    private fun imageBase64PayloadLength(obj: JsonObject): Int {
        val strings = listOfNotNull(
            (obj["image_url"] as? JsonObject)?.get("url")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull },
            (obj["image_url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull,
            (obj["url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull,
        )
        for (s in strings) {
            val marker = s.indexOf("base64,")
            if (marker >= 0) {
                val start = marker + 7
                val endQuote = s.indexOf('"', start)
                return (if (endQuote >= 0) endQuote else s.length) - start
            }
        }
        val raw = obj.toString()
        val marker = raw.indexOf("base64,")
        if (marker < 0) return raw.length
        val start = marker + 7
        val endQuote = raw.indexOf('"', start)
        return (if (endQuote >= 0) endQuote else raw.length) - start
    }

    private fun contentBlockTokens(blocks: JsonArray?): Pair<Long, Long> {
        if (blocks == null) return 0L to 0L
        var textT = 0L
        var attachT = 0L
        blocks.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            when (obj["type"]?.jsonPrimitive?.contentOrNullSafe()) {
                "image_url", "image" -> {
                    val payloadLen = imageBase64PayloadLength(obj)
                    attachT += (payloadLen / 20L).coerceAtLeast(256L)
                }
                else -> textT += textTokens(obj.toString())
            }
        }
        return textT to attachT
    }

    private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? =
        runCatching { content }.getOrNull()

    fun hasUnboundedInput(messages: List<AgentMessage>): Boolean {
        for (msg in messages) {
            val blocks = msg.contentBlocks ?: continue
            for (el in blocks) {
                val obj = el as? JsonObject ?: continue
                when (obj["type"]?.jsonPrimitive?.contentOrNullSafe()) {
                    "file", "image_url", "image", "document" -> return true
                }
            }
        }
        return false
    }

    fun estimate(messages: List<AgentMessage>, tools: List<ToolSpec>, maxOutputTokens: Int): InputEstimate {
        var body = 0L
        var attach = 0L
        messages.forEach { msg ->
            body += 8L + textTokens(msg.content) + textTokens(msg.reasoningContent)
            msg.toolCalls.forEach { tc -> body += textTokens(tc.name) + textTokens(tc.argumentsJson) + 8L }
            val (bt, at) = contentBlockTokens(msg.contentBlocks)
            body += bt
            attach += at
        }
        var toolT = 0L
        tools.forEach { spec -> toolT += 16L + textTokens(spec.name) + textTokens(spec.description) + textTokens(spec.parametersJson) }
        val output = maxOutputTokens.toLong().coerceAtLeast(1L)
        val upper = body + toolT + attach + 128L
        return InputEstimate(body, toolT, attach, output, upper)
    }
}

object UsageCsvExporter {
    private val headers = listOf(
        "attemptId", "logicalRequestId", "parentAttemptId", "poolKey", "runId", "conversationId",
        "workspaceKey", "kind", "providerProfileId", "providerLabel", "endpointHost", "model",
        "currency", "pricingStatus", "settlementState", "cacheHitTokens", "cacheMissTokens",
        "cacheWriteTokens", "outputTokens", "reasoningTokens", "originalAmountMicros",
        "settledCostMicrosCny", "reservedCostMicrosCny", "dayKey", "fxRateToCny", "fxSource",
        "fxDate", "createdAt", "settledAt",
    )

    private fun cell(value: Any?): String {
        val isNumericType = value is Long || value is Int || value is Double || value is Float || value is Short || value is Byte
        return com.example.dalyoko.data.CsvFormulaSafety.escapeField(value?.toString().orEmpty(), isNumericType)
    }

    fun export(entries: List<UsageLedgerEntryEntity>): String {
        val sb = StringBuilder()
        sb.append(headers.joinToString(",")).append('\n')
        entries.forEach { e ->
            val rule = PriceCalculator.parseSnapshot(e.priceSnapshotJson)
            val row = listOf(
                e.attemptId, e.logicalRequestId, e.parentAttemptId, e.poolKey, e.runId, e.conversationId,
                e.workspaceKey, e.kind, e.providerProfileId, e.providerLabel, e.endpointHost, e.model,
                e.currency, e.pricingStatus, e.settlementState, e.cacheHitTokens, e.cacheMissTokens,
                e.cacheWriteTokens, e.completionTokens, e.reasoningTokens, e.originalAmountMicros,
                e.settledCostMicros, e.reservedCostMicros, e.dayKey, rule?.fxRateToCny, rule?.fxSource,
                rule?.fxDate, e.createdAt, e.settledAt,
            )
            sb.append(row.joinToString(",") { cell(it) }).append('\n')
        }
        return sb.toString()
    }
}

data class BudgetLimits(
    val dailyLimitMicros: Long = 20_000_000L,
    val taskLimitMicros: Long = 1_000_000L,
    val taskMaxRequests: Int = 40,
    val strictMode: Boolean = false,
    val maxOutputTokens: Int = 4_096,
)

data class BudgetGateConfig(
    val limits: BudgetLimits = BudgetLimits(),
    val catalog: PriceCatalog = PriceCatalog(),
)

class BudgetExceededException(
    val reasonCode: String,
    message: String,
    val poolKey: String = "",
    val limitMicros: Long = 0L,
    val remainingMicros: Long = 0L,
) : Exception(message)

data class AttemptMeta(
    val poolKey: String,
    val runId: String? = null,
    val conversationId: String? = null,
    val workspaceKey: String = "default",
    val kind: String = AttemptKinds.MAIN,
    val providerProfileId: String = "deepseek",
    val providerLabel: String = "DeepSeek",
    val providerType: String = "DEEPSEEK",
    val logicalRequestId: String? = null,
    val parentAttemptId: String? = null,
    val poolLimitMicros: Long? = null,
    val poolMaxRequests: Int? = null,
)

class AttemptContextElement(val meta: AttemptMeta) : CoroutineContext.Element {
    override val key: CoroutineContext.Key<AttemptContextElement> get() = Key
    companion object Key : CoroutineContext.Key<AttemptContextElement>
}

data class AttemptPermit(
    val attemptId: String,
    val logicalRequestId: String,
    val parentAttemptId: String,
    val maxTokens: Int,
    val reservedCostMicros: Long,
    val priced: Boolean,
    val rule: PriceRule?,
    val poolKey: String,
    val estimate: InputEstimate,
)

data class AttemptResult<T>(
    val value: T,
    val usageJson: String? = null,
    val explicitHttpRejection: Boolean = false,
)

data class CostEstimatePreview(
    val lowCnyMicros: Long?,
    val highCnyMicros: Long?,
    val estimate: InputEstimate,
    val rule: PriceRule?,
    val taskLimitMicros: Long,
    val remainingDailyMicros: Long,
)
