package com.example.dalyoko.data.budget

import com.example.dalyoko.data.AnthropicApiException
import com.example.dalyoko.data.DeepSeekApiException
import com.example.dalyoko.data.local.BudgetPoolEntity
import com.example.dalyoko.data.local.BudgetReservationEntity
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.harness.AgentMessage
import com.example.dalyoko.harness.ToolSpec
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class PoolBudgetSummary(
    val poolKey: String,
    val limitMicros: Long,
    val maxRequests: Int,
    val settledMicros: Long,
    val reservedMicros: Long,
    val pendingMicros: Long,
    val remainingMicros: Long,
    val requestCount: Int,
)

class BudgetGate(
    private val store: BudgetStore,
    private val configProvider: suspend () -> BudgetGateConfig,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    // Daily budget uses the device local calendar day (device default timezone, documented semantics;
    // inject dayKeyProvider explicitly for fixed-timezone daily budgets). Kept unchanged for ledger day-key compatibility.
    private val dayKeyProvider: () -> String = { SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMillis())) },
) {
    private val mutex = Mutex()
    private val activePermits = HashSet<String>()
    private val _budgetBlocks = MutableSharedFlow<BudgetExceededException>(extraBufferCapacity = 16)
    val budgetBlocks: SharedFlow<BudgetExceededException> = _budgetBlocks.asSharedFlow()
    private val _attachmentCostWarnings = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val attachmentCostWarnings: SharedFlow<String> = _attachmentCostWarnings.asSharedFlow()

    suspend fun precheckUnboundedAttachments(poolKey: String, count: Int, label: String, poolLimitMicros: Long? = null) {
        val config = configProvider()
        val limits = config.limits
        val day = dayKeyProvider()
        val failure: BudgetExceededException? = mutex.withLock {
            val poolRow = store.getPool(poolKey)
            val poolLimit = poolRow?.limitMicros ?: poolLimitMicros ?: limits.taskLimitMicros
            val poolMaxRequests = poolRow?.maxRequests ?: limits.taskMaxRequests
            val poolUsed = store.sumOccupiedByPool(poolKey)
            val dayUsed = store.sumOccupiedByDay(day)
            val poolRemaining = (poolLimit - poolUsed).coerceAtLeast(0L)
            val dayRemaining = (limits.dailyLimitMicros - dayUsed).coerceAtLeast(0L)
            when {
                limits.strictMode -> BudgetExceededException(
                    "NO_UPPER_BOUND_STRICT",
                    "严格预算模式下无法可靠估算文档/图片/远程附件的 Token 上界，已在附件上传与模型请求前暂停发送。草稿与附件已保留；请移除附件、改用纯文本，或在设置中关闭严格预算模式后重试。",
                    poolKey, poolLimit, poolRemaining,
                )
                dayRemaining <= 0L -> BudgetExceededException(
                    "DAILY_LIMIT", "今日预算额度已用完，已在上传附件与发送前暂停（不自动切换服务商）", poolKey, limits.dailyLimitMicros, 0L,
                )
                poolRemaining <= 0L -> BudgetExceededException(
                    "TASK_LIMIT", "本次任务预算已用完，已在上传附件与发送前暂停", poolKey, poolLimit, poolRemaining,
                )
                store.countByPool(poolKey) >= poolMaxRequests -> BudgetExceededException(
                    "MAX_REQUESTS", "本任务模型请求次数已达上限（$poolMaxRequests 次），已在上传附件与发送前暂停", poolKey, poolLimit, poolRemaining,
                )
                else -> null
            }
        }
        if (failure != null) {
            _budgetBlocks.tryEmit(failure)
            throw failure
        }
        _attachmentCostWarnings.tryEmit(
            "附件费用提示：$label 经服务端解析后的实际 Token 与费用可能超出本地预估；普通预算模式继续发送，请留意任务账本。",
        )
    }

    private fun targetDefaultMaxTokens(requested: Int, thinkingBudgetTokens: Int, limits: BudgetLimits): Int {
        val baseCap = limits.maxOutputTokens.coerceAtLeast(1)
        val cap = if (thinkingBudgetTokens > 0) (thinkingBudgetTokens.toLong() + baseCap.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else baseCap
        return (if (requested > 0) requested else cap).coerceIn(1, cap)
    }

    suspend fun previewEstimate(
        messages: List<AgentMessage>,
        tools: List<ToolSpec>,
        model: String,
        providerProfileId: String,
        host: String,
        providerType: String,
        defaultMaxTokens: Int = 0,
        thinkingBudgetTokens: Int = 0,
        poolKey: String? = null,
    ): CostEstimatePreview {
        val config = configProvider()
        val day = dayKeyProvider()
        val maxTokens = targetDefaultMaxTokens(defaultMaxTokens, thinkingBudgetTokens, config.limits)
        val estimate = InputEstimator.estimate(messages, tools, maxTokens)
        val rule = config.catalog.match(providerProfileId, host, providerType, model, day)
        val (low, high) = try {
            if (rule != null) {
                val inputUpperCny = PriceCalculator.inputUpperCnyMicros(rule, estimate.upperInputTokens)
                val highOut = BigDecimal.valueOf(maxTokens.toLong()).multiply(PriceCalculator.outputCnyMicrosPerToken(rule))
                    .setScale(0, RoundingMode.CEILING).longValueExact()
                val halfCached = ParsedUsage(
                    cacheHitTokens = estimate.upperInputTokens / 2,
                    cacheMissTokens = estimate.upperInputTokens - estimate.upperInputTokens / 2,
                    cacheWriteTokens = 0,
                    outputTokens = (maxTokens / 3).coerceAtLeast(1).toLong(),
                    reasoningTokens = 0,
                )
                val lowCny = PriceCalculator.cnyMicros(rule, halfCached)
                lowCny to Math.addExact(inputUpperCny, highOut)
            } else null to null
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("预算或模型价格数值超出可表示范围，请检查单价、汇率或预算上限设置", e)
        }
        val remainingDaily = (config.limits.dailyLimitMicros - store.sumOccupiedByDay(day)).coerceAtLeast(0L)
        val taskLimit = poolKey?.let { store.getPool(it)?.limitMicros } ?: config.limits.taskLimitMicros
        return CostEstimatePreview(low, high, estimate, rule, taskLimit, remainingDaily)
    }

    suspend fun getPoolSummary(poolKey: String, defaultLimitMicros: Long? = null, defaultMaxRequests: Int? = null): PoolBudgetSummary {
        val config = configProvider()
        val pool = store.getPool(poolKey)
        val entries = store.getEntriesByPool(poolKey)
        val limit = pool?.limitMicros ?: defaultLimitMicros ?: config.limits.taskLimitMicros
        val settled = entries.filter { it.settlementState == SettlementStates.SETTLED }.sumOf { it.settledCostMicros ?: 0L }
        val reserved = entries.filter { it.settlementState == SettlementStates.RESERVED }.sumOf { it.reservedCostMicros }
        val pending = entries.filter { it.settlementState == SettlementStates.PENDING_REVIEW }.sumOf { it.reservedCostMicros }
        return PoolBudgetSummary(
            poolKey = poolKey,
            limitMicros = limit,
            maxRequests = pool?.maxRequests ?: defaultMaxRequests ?: config.limits.taskMaxRequests,
            settledMicros = settled,
            reservedMicros = reserved,
            pendingMicros = pending,
            remainingMicros = (limit - settled - reserved - pending).coerceAtLeast(0L),
            requestCount = entries.size,
        )
    }

    suspend fun addPoolBudget(poolKey: String, additionalMicros: Long, defaultLimitMicros: Long? = null, defaultMaxRequests: Int? = null): Long {
        require(additionalMicros > 0) { "追加预算必须为正数" }
        val config = configProvider()
        return mutex.withLock {
            store.transaction {
                val now = nowMillis()
                val existing = store.getPool(poolKey)
                val baseLimit = existing?.limitMicros ?: defaultLimitMicros ?: config.limits.taskLimitMicros
                val newLimit = try {
                    Math.addExact(baseLimit, additionalMicros)
                } catch (e: ArithmeticException) {
                    throw IllegalArgumentException("追加预算后总额超出可表示上限，请减小追加金额", e)
                }
                if (existing == null) {
                    store.insertPoolIgnore(BudgetPoolEntity(poolKey, newLimit, defaultMaxRequests ?: config.limits.taskMaxRequests, now, now))
                } else {
                    store.updatePoolLimit(poolKey, newLimit, existing.maxRequests, now)
                }
                newLimit
            }
        }
    }

    /**
     * After process death, requests interrupted mid-flight remain RESERVED forever and cannot be reconciled in UI.
     * Convert only non-active reservations to PENDING_REVIEW (preserving the budget hold until user reconciles usage).
     */
    suspend fun recoverStaleReservations(): Int = mutex.withLock {
        store.transaction {
            val stale = store.getReservedEntries().filter { it.attemptId !in activePermits }
            for (entry in stale) markPendingLocked(entry.attemptId)
            stale.size
        }
    }

    suspend fun reconcileAttempt(attemptId: String, usageJson: String?): Boolean {
        return mutex.withLock {
            // Bug 33: never manually reconcile an in-flight request still held in activePermits.
            if (attemptId in activePermits) return@withLock false
            store.transaction {
                val entry = store.getEntry(attemptId) ?: return@transaction false
                // Only PENDING_REVIEW entries (not still-RESERVED requests) are eligible for manual reconciliation.
                if (entry.settlementState != SettlementStates.PENDING_REVIEW || attemptId in activePermits) {
                    return@transaction false
                }
                // Unparseable/missing usage must remain PENDING_REVIEW with reservation intact, never zero-settled.
                val usage = UsageParser.parse(usageJson) ?: return@transaction false
                val rule = PriceCalculator.parseSnapshot(entry.priceSnapshotJson)
                if (entry.pricingStatus == PricingStatuses.PRICED && rule == null) {
                    return@transaction false
                }
                if (rule != null && rule.currency.uppercase() != "CNY" && runCatching { BigDecimal(rule.fxRateToCny) }.isFailure) {
                    return@transaction false
                }
                val now = nowMillis()
                val updated = if (rule != null) {
                    val cny = try {
                        PriceCalculator.cnyMicros(rule, usage)
                    } catch (_: ArithmeticException) {
                        return@transaction false
                    }
                    entry.copy(
                        settlementState = SettlementStates.SETTLED,
                        pricingStatus = PricingStatuses.PRICED,
                        settledCostMicros = cny,
                        originalAmountMicros = PriceCalculator.originalMicros(rule, usage),
                        promptTokens = usage.totalInputTokens,
                        cacheHitTokens = usage.cacheHitTokens,
                        cacheMissTokens = usage.cacheMissTokens,
                        cacheWriteTokens = usage.cacheWriteTokens,
                        completionTokens = usage.outputTokens,
                        reasoningTokens = usage.reasoningTokens,
                        updatedAt = now,
                        settledAt = now,
                    )
                } else {
                    // Unpriced model with explicit valid usage: record tokens, keep UNPRICED label (existing contract).
                    entry.copy(
                        settlementState = SettlementStates.SETTLED,
                        pricingStatus = PricingStatuses.UNPRICED,
                        settledCostMicros = 0L,
                        originalAmountMicros = 0L,
                        promptTokens = usage.totalInputTokens,
                        cacheHitTokens = usage.cacheHitTokens,
                        cacheMissTokens = usage.cacheMissTokens,
                        cacheWriteTokens = usage.cacheWriteTokens,
                        completionTokens = usage.outputTokens,
                        reasoningTokens = usage.reasoningTokens,
                        updatedAt = now,
                        settledAt = now,
                    )
                }
                store.saveEntry(updated)
                store.upsertReservation(
                    BudgetReservationEntity(attemptId, entry.poolKey, updated.settledCostMicros ?: 0L, ReservationStatuses.CONSUMED, entry.createdAt, now),
                )
                true
            }
        }
    }

    /** User-confirmed actual charged amount from provider bill; preserves original reservation and token fields. */
    suspend fun reconcileConfirmedAmount(attemptId: String, confirmedCnyMicros: Long, usageJson: String? = null): Boolean {
        if (confirmedCnyMicros < 0L) return false
        return mutex.withLock {
            if (attemptId in activePermits) return@withLock false
            store.transaction {
                val entry = store.getEntry(attemptId) ?: return@transaction false
                if (entry.settlementState != SettlementStates.PENDING_REVIEW || attemptId in activePermits) {
                    return@transaction false
                }
                val usage = if (usageJson.isNullOrBlank()) null else UsageParser.parse(usageJson)
                val now = nowMillis()
                val updated = entry.copy(
                    settlementState = SettlementStates.SETTLED,
                    settledCostMicros = confirmedCnyMicros,
                    promptTokens = usage?.totalInputTokens ?: entry.promptTokens,
                    cacheHitTokens = usage?.cacheHitTokens ?: entry.cacheHitTokens,
                    cacheMissTokens = usage?.cacheMissTokens ?: entry.cacheMissTokens,
                    cacheWriteTokens = usage?.cacheWriteTokens ?: entry.cacheWriteTokens,
                    completionTokens = usage?.outputTokens ?: entry.completionTokens,
                    reasoningTokens = usage?.reasoningTokens ?: entry.reasoningTokens,
                    updatedAt = now,
                    settledAt = now,
                )
                store.saveEntry(updated)
                store.upsertReservation(
                    BudgetReservationEntity(attemptId, entry.poolKey, updated.settledCostMicros ?: 0L, ReservationStatuses.CONSUMED, entry.createdAt, now),
                )
                true
            }
        }
    }

    /** Explicit standalone user-confirmed zero-cost release (separate from usage-based reconcile). */
    suspend fun confirmZeroCostAttempt(attemptId: String): Boolean {
        return mutex.withLock {
            if (attemptId in activePermits) return@withLock false
            store.transaction {
                val entry = store.getEntry(attemptId) ?: return@transaction false
                if (entry.settlementState != SettlementStates.PENDING_REVIEW || attemptId in activePermits) {
                    return@transaction false
                }
                val now = nowMillis()
                store.saveEntry(
                    entry.copy(
                        settlementState = SettlementStates.RELEASED,
                        settledCostMicros = 0L,
                        originalAmountMicros = 0L,
                        updatedAt = now,
                        settledAt = now,
                    ),
                )
                store.upsertReservation(
                    BudgetReservationEntity(attemptId, entry.poolKey, 0L, ReservationStatuses.RELEASED, entry.createdAt, now),
                )
                true
            }
        }
    }

    suspend fun <T> withAttempt(
        baseUrl: String,
        host: String,
        providerType: String,
        model: String,
        messages: List<AgentMessage>,
        tools: List<ToolSpec>,
        defaultMaxTokens: Int,
        minOutputTokens: Int = 1,
        thinkingBudgetTokens: Int = 0,
        logicalRequestId: String? = null,
        parentAttemptId: String? = null,
        kindOverride: String? = null,
        hasUnboundedInput: Boolean = false,
        block: suspend (AttemptPermit) -> AttemptResult<T>,
    ): T {
        val permit = try {
            mutex.withLock {
                val p = reservePermit(
                    baseUrl, host, providerType, model, messages, tools,
                    defaultMaxTokens, minOutputTokens, thinkingBudgetTokens,
                    logicalRequestId, parentAttemptId, kindOverride, hasUnboundedInput,
                )
                activePermits.add(p.attemptId)
                p
            }
        } catch (e: BudgetExceededException) {
            _budgetBlocks.tryEmit(e)
            throw e
        }
        try {
            val outcome = block(permit)
            mutex.withLock {
                store.transaction {
                    settleLocked(permit, outcome.usageJson, outcome.explicitHttpRejection)
                }
            }
            return outcome.value
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                mutex.withLock { store.transaction { markPendingLocked(permit.attemptId) } }
            }
            throw cancel
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                mutex.withLock {
                    store.transaction {
                        val code = httpStatusOf(failure)
                        if (code != null && code in 400..499 && code != 408) releaseLocked(permit.attemptId)
                        else markPendingLocked(permit.attemptId)
                    }
                }
            }
            throw failure
        } finally {
            withContext(NonCancellable) { mutex.withLock { activePermits.remove(permit.attemptId) } }
        }
    }

    private suspend fun reservePermit(
        baseUrl: String,
        host: String,
        providerType: String,
        model: String,
        messages: List<AgentMessage>,
        tools: List<ToolSpec>,
        defaultMaxTokens: Int,
        minOutputTokens: Int,
        thinkingBudgetTokens: Int,
        logicalRequestIdParam: String?,
        parentAttemptIdParam: String?,
        kindOverride: String?,
        hasUnboundedInput: Boolean,
    ): AttemptPermit {
        val config = configProvider()
        val limits = config.limits
        val ctxMeta = currentCoroutineContext()[AttemptContextElement]?.meta
        val day = dayKeyProvider()
        val now = nowMillis()
        val poolKey = ctxMeta?.poolKey ?: "unscoped"
        val meta = ctxMeta ?: AttemptMeta(
            poolKey = poolKey, kind = kindOverride ?: AttemptKinds.MAIN,
            providerProfileId = if (providerType == "DEEPSEEK") "deepseek" else "custom",
            providerLabel = if (providerType == "DEEPSEEK") "DeepSeek" else host,
            providerType = providerType,
        )
        val poolKeyFinal = meta.poolKey
        return store.transaction {
            val poolRow = store.getPool(poolKeyFinal)
            val poolLimit = poolRow?.limitMicros ?: meta.poolLimitMicros ?: limits.taskLimitMicros
            val poolMaxRequests = poolRow?.maxRequests ?: meta.poolMaxRequests ?: limits.taskMaxRequests
            store.insertPoolIgnore(BudgetPoolEntity(poolKeyFinal, poolLimit, poolMaxRequests, now, now))

            val poolCount = store.countByPool(poolKeyFinal)
            if (poolCount >= poolMaxRequests) {
                throw BudgetExceededException(
                    "MAX_REQUESTS",
                    "本任务模型请求次数已达上限（$poolMaxRequests 次），已暂停发送",
                    poolKeyFinal, poolLimit, 0L,
                )
            }

            val poolUsed = store.sumOccupiedByPool(poolKeyFinal)
            val dayUsed = store.sumOccupiedByDay(day)
            val poolRemaining = (poolLimit - poolUsed).coerceAtLeast(0L)
            val dayRemaining = (limits.dailyLimitMicros - dayUsed).coerceAtLeast(0L)
            if (dayRemaining <= 0L) {
                throw BudgetExceededException(
                    "DAILY_LIMIT", "今日预算额度已用完，已暂停发送（不自动切换服务商）", poolKeyFinal, limits.dailyLimitMicros, 0L,
                )
            }
            if (poolRemaining <= 0L) {
                throw BudgetExceededException(
                    "TASK_LIMIT", "本次任务预算已用完，可选择缩减范围、追加预算或停止", poolKeyFinal, poolLimit, 0L,
                )
            }

            if (limits.strictMode && hasUnboundedInput) {
                throw BudgetExceededException("NO_UPPER_BOUND_STRICT", "严格预算模式下存在无法估算上界的输入，已暂停发送", poolKeyFinal, poolLimit, poolRemaining)
            }

            val targetDefault = targetDefaultMaxTokens(defaultMaxTokens, thinkingBudgetTokens, limits)
            val estimate = InputEstimator.estimate(messages, tools, targetDefault)
            val rule = config.catalog.match(meta.providerProfileId, host, providerType, model, day)
            if (rule == null && limits.strictMode) {
                throw BudgetExceededException("UNPRICED_STRICT", "该服务商/模型未配置价格，严格预算模式下已暂停发送", poolKeyFinal, poolLimit, poolRemaining)
            }

            val available = minOf(poolRemaining, dayRemaining)
            var maxTokens = targetDefault
            var reservedCost = 0L
            if (rule != null) {
                try {
                    val inputUpper = PriceCalculator.inputUpperCnyMicros(rule, estimate.upperInputTokens)
                    val outPerToken = PriceCalculator.outputCnyMicrosPerToken(rule)
                    val targetDefaultBd = BigDecimal.valueOf(targetDefault.toLong())
                    val affordableBd: BigDecimal = if (outPerToken.compareTo(BigDecimal.ZERO) <= 0) {
                        targetDefaultBd
                    } else {
                        BigDecimal.valueOf(available).subtract(BigDecimal.valueOf(inputUpper))
                            .divide(outPerToken, 0, RoundingMode.FLOOR)
                            .let { if (it.compareTo(BigDecimal.ZERO) < 0) BigDecimal.ZERO else it }
                    }
                    // Compare BigDecimal before converting to Int/Long so huge quotients never wrap around Long.
                    val effectiveBd = if (affordableBd.compareTo(targetDefaultBd) < 0) affordableBd else targetDefaultBd
                    maxTokens = effectiveBd.toInt()
                    if (maxTokens < minOutputTokens || inputUpper >= available) {
                        val code = if (dayRemaining <= poolRemaining) "DAILY_LIMIT" else "TASK_LIMIT"
                        throw BudgetExceededException(
                            code,
                            "剩余预算不足以支付本轮最低输出预留，已暂停发送（未发出请求）",
                            poolKeyFinal, if (code == "DAILY_LIMIT") limits.dailyLimitMicros else poolLimit, available,
                        )
                    }
                    val outCost = BigDecimal.valueOf(maxTokens.toLong()).multiply(outPerToken)
                        .setScale(0, RoundingMode.CEILING).longValueExact()
                    reservedCost = Math.addExact(inputUpper, outCost)
                } catch (e: ArithmeticException) {
                    throw IllegalArgumentException("预算或模型价格数值超出可表示范围，请检查单价、汇率或预算上限设置", e)
                }
            } else {
                maxTokens = targetDefault.coerceAtLeast(minOutputTokens)
            }

            val attemptId = UUID.randomUUID().toString()
            val logicalId = logicalRequestIdParam ?: meta.logicalRequestId ?: UUID.randomUUID().toString()
            val parentId = parentAttemptIdParam ?: meta.parentAttemptId ?: logicalId
            val kind = kindOverride ?: meta.kind
            val entry = UsageLedgerEntryEntity(
                attemptId = attemptId,
                logicalRequestId = logicalId,
                parentAttemptId = parentId,
                poolKey = poolKeyFinal,
                runId = meta.runId,
                conversationId = meta.conversationId,
                workspaceKey = meta.workspaceKey,
                kind = kind,
                providerProfileId = meta.providerProfileId,
                providerLabel = meta.providerLabel,
                baseUrl = baseUrl,
                endpointHost = host,
                model = model,
                currency = rule?.currency ?: "CNY",
                pricingStatus = if (rule != null) PricingStatuses.PRICED else PricingStatuses.UNPRICED,
                settlementState = SettlementStates.RESERVED,
                promptTokens = null, cacheHitTokens = null, cacheMissTokens = null,
                cacheWriteTokens = null, completionTokens = null, reasoningTokens = null,
                originalAmountMicros = null, settledCostMicros = null,
                reservedCostMicros = reservedCost,
                maxTokensReserved = maxTokens,
                dayKey = day,
                priceSnapshotJson = rule?.let { PriceCalculator.snapshotJson(it) },
                estimateBreakdownJson = estimate.copy(outputReserveTokens = maxTokens.toLong()).breakdownJson(),
                createdAt = now,
                updatedAt = now,
                settledAt = null,
            )
            val inserted = store.insertEntryIgnore(entry)
            if (inserted != -1L) {
                store.upsertReservation(
                    BudgetReservationEntity(attemptId, poolKeyFinal, reservedCost, ReservationStatuses.ACTIVE, now, now),
                )
            }
            AttemptPermit(attemptId, logicalId, parentId, maxTokens, reservedCost, rule != null, rule, poolKeyFinal, estimate)
        }
    }

    private suspend fun settleLocked(permit: AttemptPermit, usageJson: String?, explicitHttpRejection: Boolean) {
        val entry = store.getEntry(permit.attemptId) ?: return
        if (entry.settlementState != SettlementStates.RESERVED) return
        val now = nowMillis()
        if (explicitHttpRejection) {
            store.saveEntry(entry.copy(settlementState = SettlementStates.RELEASED, settledCostMicros = 0L, originalAmountMicros = 0L, updatedAt = now, settledAt = now))
            store.upsertReservation(BudgetReservationEntity(entry.attemptId, entry.poolKey, 0L, ReservationStatuses.RELEASED, entry.createdAt, now))
            return
        }
        val usage = UsageParser.parse(usageJson)
        if (usage == null) {
            markPendingLocked(entry.attemptId)
            return
        }
        val rule = permit.rule
        if (rule != null) {
            val cny = try {
                PriceCalculator.cnyMicros(rule, usage)
            } catch (_: ArithmeticException) {
                markPendingLocked(entry.attemptId)
                return
            }
            store.saveEntry(
                entry.copy(
                    settlementState = SettlementStates.SETTLED,
                    pricingStatus = PricingStatuses.PRICED,
                    settledCostMicros = cny,
                    originalAmountMicros = PriceCalculator.originalMicros(rule, usage),
                    promptTokens = usage.totalInputTokens,
                    cacheHitTokens = usage.cacheHitTokens,
                    cacheMissTokens = usage.cacheMissTokens,
                    cacheWriteTokens = usage.cacheWriteTokens,
                    completionTokens = usage.outputTokens,
                    reasoningTokens = usage.reasoningTokens,
                    updatedAt = now, settledAt = now,
                ),
            )
            store.upsertReservation(BudgetReservationEntity(entry.attemptId, entry.poolKey, cny, ReservationStatuses.CONSUMED, entry.createdAt, now))
        } else {
            store.saveEntry(
                entry.copy(
                    settlementState = SettlementStates.SETTLED,
                    pricingStatus = PricingStatuses.UNPRICED,
                    settledCostMicros = 0L, originalAmountMicros = 0L,
                    promptTokens = usage.totalInputTokens,
                    cacheHitTokens = usage.cacheHitTokens,
                    cacheMissTokens = usage.cacheMissTokens,
                    cacheWriteTokens = usage.cacheWriteTokens,
                    completionTokens = usage.outputTokens,
                    reasoningTokens = usage.reasoningTokens,
                    updatedAt = now, settledAt = now,
                ),
            )
            store.upsertReservation(BudgetReservationEntity(entry.attemptId, entry.poolKey, 0L, ReservationStatuses.CONSUMED, entry.createdAt, now))
        }
    }

    private suspend fun markPendingLocked(attemptId: String) {
        val entry = store.getEntry(attemptId) ?: return
        if (entry.settlementState != SettlementStates.RESERVED) return
        val now = nowMillis()
        store.saveEntry(entry.copy(settlementState = SettlementStates.PENDING_REVIEW, updatedAt = now))
        // Keep ACTIVE reservation hold so unknown outcomes never count as free.
        store.upsertReservation(
            store.getReservation(attemptId)?.copy(updatedAt = now)
                ?: BudgetReservationEntity(attemptId, entry.poolKey, entry.reservedCostMicros, ReservationStatuses.ACTIVE, entry.createdAt, now),
        )
    }

    private suspend fun releaseLocked(attemptId: String) {
        val entry = store.getEntry(attemptId) ?: return
        if (entry.settlementState != SettlementStates.RESERVED) return
        val now = nowMillis()
        store.saveEntry(entry.copy(settlementState = SettlementStates.RELEASED, settledCostMicros = 0L, originalAmountMicros = 0L, updatedAt = now, settledAt = now))
        store.upsertReservation(BudgetReservationEntity(attemptId, entry.poolKey, 0L, ReservationStatuses.RELEASED, entry.createdAt, now))
    }

    private fun httpStatusOf(t: Throwable): Int? = when (t) {
        is DeepSeekApiException -> t.statusCode
        is AnthropicApiException -> t.statusCode
        else -> null
    }
}
