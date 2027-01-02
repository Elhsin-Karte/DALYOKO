package com.example.dalyoko.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.TerminalRunTool
import com.example.dalyoko.harness.ToolCatalog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal val Context.dataStore by preferencesDataStore(name = "dalyoko_settings")

internal fun isValidWhitelistedPrefValue(k: String, raw: String): Boolean {
    val sep = raw.indexOf(':')
    if (sep <= 0) return false
    val type = raw.substring(0, sep)
    val body = raw.substring(sep + 1)
    return when (k to type) {
        "default_model" to "str" -> body.isNotBlank() && body.length <= 128
        "permission_mode" to "str" -> AgentPermissionMode.entries.any { it.storageKey == body }
        "usd_to_cny_rate" to "str" -> {
            val bd = runCatching { java.math.BigDecimal(body.trim()) }.getOrNull()
            bd != null && bd > java.math.BigDecimal.ZERO && bd < java.math.BigDecimal(1000)
        }
        "context_window_tokens" to "int" -> body.toIntOrNull()?.let { it in SettingsStore.ALLOWED_CONTEXT_WINDOWS } == true
        "task_max_requests" to "int" -> body.toIntOrNull()?.let { it in 1..500 } == true
        "max_output_tokens_budget" to "int" -> body.toIntOrNull()?.let { it in SettingsStore.ALLOWED_OUTPUT_TOKEN_BUDGETS } == true
        "daily_budget_micros" to "long", "task_budget_micros" to "long" -> body.toLongOrNull()?.let { it > 0L } == true
        "prewarm_summary_enabled" to "bool", "subagent_enabled" to "bool", "strict_budget_mode" to "bool",
        "pro_ui_mode_enabled" to "bool", "privacy_secure_screen_enabled" to "bool",
        -> body == "true" || body == "false"
        else -> false
    }
}

class SettingsStore(private val context: Context) {
    private val defaultModelKey = stringPreferencesKey("default_model")
    private val disabledToolsKey = stringSetPreferencesKey("disabled_tools")
    private val terminalEnabledKey = booleanPreferencesKey("terminal_enabled_by_user")
    private val demoModeKey = booleanPreferencesKey("demo_mode_enabled")
    private val demoConversationIdsKey = stringSetPreferencesKey("demo_conversation_ids")
    private val permissionModeKey = stringPreferencesKey("permission_mode")
    private val permissionModeRevisionKey = longPreferencesKey("permission_mode_revision")
    private val toolApprovalProfileKey = stringPreferencesKey("tool_approval_profile")
    private val providerProfilesKey = stringPreferencesKey("provider_profiles_json")
    private val activeProviderIdKey = stringPreferencesKey("active_provider_id")
    private val contextWindowTokensKey = intPreferencesKey("context_window_tokens")
    private val prewarmSummaryKey = booleanPreferencesKey("prewarm_summary_enabled")
    private val policyMigratedKey = booleanPreferencesKey("interaction_policy_v5_migrated")
    private val subagentEnabledKey = booleanPreferencesKey("subagent_enabled")
    private val activeWorkspaceIdKey = stringPreferencesKey("active_workspace_id")
    private val dailyBudgetMicrosKey = longPreferencesKey("daily_budget_micros")
    private val taskBudgetMicrosKey = longPreferencesKey("task_budget_micros")
    private val taskMaxRequestsKey = intPreferencesKey("task_max_requests")
    private val strictBudgetModeKey = booleanPreferencesKey("strict_budget_mode")
    private val maxOutputTokensBudgetKey = intPreferencesKey("max_output_tokens_budget")
    private val customPriceRulesKey = stringPreferencesKey("custom_price_rules_json")
    private val usdToCnyRateKey = stringPreferencesKey("usd_to_cny_rate")
    private val proUiModeKey = booleanPreferencesKey("pro_ui_mode_enabled")

    val proUiModeEnabled: Flow<Boolean> = context.dataStore.data.map { it[proUiModeKey] ?: false }

    suspend fun setProUiModeEnabled(enabled: Boolean) {
        context.dataStore.edit { it[proUiModeKey] = enabled }
    }

    private val privacySecureScreenKey = booleanPreferencesKey("privacy_secure_screen_enabled")
    val privacySecureScreenEnabled: Flow<Boolean> = context.dataStore.data.map { it[privacySecureScreenKey] ?: false }
    suspend fun setPrivacySecureScreenEnabled(enabled: Boolean) {
        context.dataStore.edit { it[privacySecureScreenKey] = enabled }
    }

    private val autoApproveSendReviewKey = booleanPreferencesKey("auto_approve_send_review")
    val autoApproveSendReview: Flow<Boolean> = context.dataStore.data.map { it[autoApproveSendReviewKey] ?: false }
    fun setAutoApproveSendReview(enabled: Boolean?) {
        kotlinx.coroutines.runBlocking { context.dataStore.edit { it[autoApproveSendReviewKey] = (enabled == true) } }
    }

    private val autoSkipContinueConfirmKey = booleanPreferencesKey("auto_skip_continue_confirm")
    val autoSkipContinueConfirm: Flow<Boolean> = context.dataStore.data.map { it[autoSkipContinueConfirmKey] ?: false }
    fun setAutoSkipContinueConfirm(enabled: Boolean?) {
        kotlinx.coroutines.runBlocking { context.dataStore.edit { it[autoSkipContinueConfirmKey] = (enabled == true) } }
    }

    private val autoSkipAskUserQuestionKey = booleanPreferencesKey("auto_skip_ask_user_question")
    val autoSkipAskUserQuestion: Flow<Boolean> = context.dataStore.data.map { it[autoSkipAskUserQuestionKey] ?: false }
    fun setAutoSkipAskUserQuestion(enabled: Boolean?) {
        kotlinx.coroutines.runBlocking { context.dataStore.edit { it[autoSkipAskUserQuestionKey] = (enabled == true) } }
    }

    private val disabledContextPinsKey = stringSetPreferencesKey("disabled_context_pin_ids")
    val disabledContextPinIds: Flow<Set<String>> = context.dataStore.data.map { it[disabledContextPinsKey] ?: emptySet() }
    suspend fun setContextPinDisabled(pinId: String, disabled: Boolean) {
        if (pinId.isBlank()) return
        context.dataStore.edit { prefs ->
            val cur = prefs[disabledContextPinsKey].orEmpty()
            prefs[disabledContextPinsKey] = if (disabled) cur + pinId else cur - pinId
        }
    }

    suspend fun exportWhitelistedPreferences(): Map<String, String> {
        val p = context.dataStore.data.first()
        val out = LinkedHashMap<String, String>()
        p[defaultModelKey]?.let { out["default_model"] = "str:$it" }
        p[permissionModeKey]?.let { out["permission_mode"] = "str:$it" }
        p[contextWindowTokensKey]?.let { out["context_window_tokens"] = "int:$it" }
        p[prewarmSummaryKey]?.let { out["prewarm_summary_enabled"] = "bool:$it" }
        p[subagentEnabledKey]?.let { out["subagent_enabled"] = "bool:$it" }
        p[dailyBudgetMicrosKey]?.let { out["daily_budget_micros"] = "long:$it" }
        p[taskBudgetMicrosKey]?.let { out["task_budget_micros"] = "long:$it" }
        p[taskMaxRequestsKey]?.let { out["task_max_requests"] = "int:$it" }
        p[strictBudgetModeKey]?.let { out["strict_budget_mode"] = "bool:$it" }
        p[maxOutputTokensBudgetKey]?.let { out["max_output_tokens_budget"] = "int:$it" }
        p[usdToCnyRateKey]?.let { out["usd_to_cny_rate"] = "str:$it" }
        p[proUiModeKey]?.let { out["pro_ui_mode_enabled"] = "bool:$it" }
        p[privacySecureScreenKey]?.let { out["privacy_secure_screen_enabled"] = "bool:$it" }
        return out
    }

    suspend fun restoreWhitelistedPreferences(values: Map<String, String>) {
        for ((k, raw) in values) {
            require(isValidWhitelistedPrefValue(k, raw)) { "白名单偏好 $k 的值非法、越界或类型前缀不符，已拒绝整批写入：$raw" }
        }
        context.dataStore.edit { prefs ->
            for ((k, raw) in values) {
                val sep = raw.indexOf(':')
                val body = raw.substring(sep + 1)
                when (k) {
                    "default_model" -> prefs[defaultModelKey] = body
                    "permission_mode" -> {
                        val mode = AgentPermissionMode.entries.first { it.storageKey == body }
                        val oldMode = prefs[permissionModeKey]
                        val wasMigrated = prefs[policyMigratedKey] ?: false
                        prefs[policyMigratedKey] = true
                        prefs[permissionModeKey] = mode.storageKey
                        if (!wasMigrated || oldMode != mode.storageKey) {
                            prefs[permissionModeRevisionKey] = (prefs[permissionModeRevisionKey] ?: 0L) + 1
                        }
                    }
                    "usd_to_cny_rate" -> prefs[usdToCnyRateKey] = body
                    "context_window_tokens" -> prefs[contextWindowTokensKey] = body.toInt()
                    "task_max_requests" -> prefs[taskMaxRequestsKey] = body.toInt()
                    "max_output_tokens_budget" -> prefs[maxOutputTokensBudgetKey] = body.toInt()
                    "daily_budget_micros" -> prefs[dailyBudgetMicrosKey] = body.toLong()
                    "task_budget_micros" -> prefs[taskBudgetMicrosKey] = body.toLong()
                    "prewarm_summary_enabled" -> prefs[prewarmSummaryKey] = (body == "true")
                    "subagent_enabled" -> {
                        val b = (body == "true")
                        if ((prefs[subagentEnabledKey] ?: false) != b) prefs[permissionModeRevisionKey] = (prefs[permissionModeRevisionKey] ?: 0L) + 1
                        prefs[subagentEnabledKey] = b
                    }
                    "strict_budget_mode" -> prefs[strictBudgetModeKey] = (body == "true")
                    "pro_ui_mode_enabled" -> prefs[proUiModeKey] = (body == "true")
                    "privacy_secure_screen_enabled" -> prefs[privacySecureScreenKey] = (body == "true")
                }
            }
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    val defaultModel: Flow<String> = context.dataStore.data.map {
        it[defaultModelKey] ?: DEFAULT_MODEL_ID
    }

    val demoModeEnabled: Flow<Boolean> = context.dataStore.data.map { it[demoModeKey] ?: false }

    val demoConversationIds: Flow<Set<String>> = context.dataStore.data.map {
        it[demoConversationIdsKey] ?: emptySet()
    }

    val providerProfiles: Flow<List<ProviderProfile>> = context.dataStore.data.map { prefs ->
        mergeProfiles(prefs[providerProfilesKey])
    }

    val activeProviderId: Flow<String> = context.dataStore.data.map {
        it[activeProviderIdKey] ?: DEEPSEEK_PROFILE_ID
    }

    val activeProfile: Flow<ProviderProfile> = combine(providerProfiles, activeProviderId) { profiles, id ->
        profiles.firstOrNull { it.id == id } ?: BUILT_IN_DEEPSEEK_PROFILE
    }

    val contextWindowTokens: Flow<Int> = context.dataStore.data.map {
        val stored = it[contextWindowTokensKey] ?: DEFAULT_CONTEXT_WINDOW_TOKENS
        if (stored in ALLOWED_CONTEXT_WINDOWS) stored else DEFAULT_CONTEXT_WINDOW_TOKENS
    }

    val prewarmSummaryEnabled: Flow<Boolean> = context.dataStore.data.map {
        it[prewarmSummaryKey] ?: false
    }

    val dailyBudgetMicros: Flow<Long> = context.dataStore.data.map { it[dailyBudgetMicrosKey] ?: DEFAULT_DAILY_BUDGET_MICROS }
    val taskBudgetMicros: Flow<Long> = context.dataStore.data.map { it[taskBudgetMicrosKey] ?: DEFAULT_TASK_BUDGET_MICROS }
    val taskMaxRequests: Flow<Int> = context.dataStore.data.map { it[taskMaxRequestsKey] ?: DEFAULT_TASK_MAX_REQUESTS }
    val strictBudgetMode: Flow<Boolean> = context.dataStore.data.map { it[strictBudgetModeKey] ?: false }
    val maxOutputTokensBudget: Flow<Int> = context.dataStore.data.map {
        val v = it[maxOutputTokensBudgetKey] ?: DEFAULT_MAX_OUTPUT_TOKENS_BUDGET
        if (v in ALLOWED_OUTPUT_TOKEN_BUDGETS) v else DEFAULT_MAX_OUTPUT_TOKENS_BUDGET
    }
    val customPriceRules: Flow<List<com.example.dalyoko.data.budget.PriceRule>> = context.dataStore.data.map {
        decodePriceRules(it[customPriceRulesKey])
    }
    val usdToCnyRate: Flow<String> = context.dataStore.data.map { it[usdToCnyRateKey] ?: com.example.dalyoko.data.budget.PriceCatalog.DEFAULT_USD_TO_CNY }

    private fun decodePriceRules(raw: String?): List<com.example.dalyoko.data.budget.PriceRule> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<com.example.dalyoko.data.budget.PriceRule>>(raw) }.getOrDefault(emptyList())
            .map { it.copy(isCustom = true) }
    }

    private fun decodePriceRulesForWrite(raw: String?): List<com.example.dalyoko.data.budget.PriceRule> {
        if (raw == null) return emptyList()
        if (raw.isBlank()) throw IllegalArgumentException("自定义价目规则数据为空字符串（异常值），已拒绝覆盖写入以保护原有规则")
        try {
            return json.decodeFromString<List<com.example.dalyoko.data.budget.PriceRule>>(raw).map { it.copy(isCustom = true) }
        } catch (e: Exception) {
            throw IllegalArgumentException("自定义价目规则数据已损坏，已拒绝本次修改以免清空原有规则（原数据未改动）", e)
        }
    }

    suspend fun budgetConfigSnapshot(): com.example.dalyoko.data.budget.BudgetGateConfig {
        val prefs = context.dataStore.data.first()
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        return com.example.dalyoko.data.budget.BudgetGateConfig(
            limits = com.example.dalyoko.data.budget.BudgetLimits(
                dailyLimitMicros = prefs[dailyBudgetMicrosKey]?.takeIf { it > 0L } ?: DEFAULT_DAILY_BUDGET_MICROS,
                taskLimitMicros = prefs[taskBudgetMicrosKey]?.takeIf { it > 0L } ?: DEFAULT_TASK_BUDGET_MICROS,
                taskMaxRequests = prefs[taskMaxRequestsKey]?.takeIf { it in 1..500 } ?: DEFAULT_TASK_MAX_REQUESTS,
                strictMode = prefs[strictBudgetModeKey] ?: false,
                maxOutputTokens = (prefs[maxOutputTokensBudgetKey] ?: DEFAULT_MAX_OUTPUT_TOKENS_BUDGET)
                    .let { if (it in ALLOWED_OUTPUT_TOKEN_BUDGETS) it else DEFAULT_MAX_OUTPUT_TOKENS_BUDGET },
            ),
            catalog = com.example.dalyoko.data.budget.PriceCatalog(
                customRules = decodePriceRules(prefs[customPriceRulesKey]),
                usdToCnyRate = prefs[usdToCnyRateKey]?.takeIf { r -> runCatching { java.math.BigDecimal(r) }.getOrNull()?.let { b -> b > java.math.BigDecimal.ZERO && b < java.math.BigDecimal(1000) } == true } ?: com.example.dalyoko.data.budget.PriceCatalog.DEFAULT_USD_TO_CNY,
                fxDate = day,
            ),
        )
    }

    suspend fun setDailyBudgetMicros(micros: Long) {
        require(micros > 0) { "每日预算必须大于 0" }
        context.dataStore.edit { it[dailyBudgetMicrosKey] = micros }
    }

    suspend fun setTaskBudgetMicros(micros: Long) {
        require(micros > 0) { "单任务预算必须大于 0" }
        context.dataStore.edit { it[taskBudgetMicrosKey] = micros }
    }

    suspend fun setTaskMaxRequests(count: Int) {
        require(count in 1..500) { "单任务请求次数上限须在 1–500 之间" }
        context.dataStore.edit { it[taskMaxRequestsKey] = count }
    }

    suspend fun setStrictBudgetMode(enabled: Boolean) {
        context.dataStore.edit { it[strictBudgetModeKey] = enabled }
    }

    suspend fun setMaxOutputTokensBudget(tokens: Int) {
        require(tokens in ALLOWED_OUTPUT_TOKEN_BUDGETS) { "不支持的输出上限档位" }
        context.dataStore.edit { it[maxOutputTokensBudgetKey] = tokens }
    }

    suspend fun setUsdToCnyRate(rate: String) {
        val parsed = runCatching { java.math.BigDecimal(rate.trim()) }.getOrNull()
        require(parsed != null && parsed > java.math.BigDecimal.ZERO && parsed < java.math.BigDecimal(1000)) { "汇率格式无效" }
        context.dataStore.edit { it[usdToCnyRateKey] = parsed.toPlainString() }
    }

    suspend fun upsertCustomPriceRule(rule: com.example.dalyoko.data.budget.PriceRule) {
        require(rule.ruleId.isNotBlank() && rule.modelPattern.isNotBlank() && rule.providerMatch.isNotBlank()) { "价目规则字段不能为空" }
        require(rule.currency.uppercase() in setOf("CNY", "USD")) { "币种仅支持 CNY 或 USD" }
        require(
            rule.cacheHitMicrosPerMillion >= 0 && rule.cacheMissMicrosPerMillion >= 0 &&
                rule.cacheWriteMicrosPerMillion >= 0 && rule.outputMicrosPerMillion >= 0,
        ) { "单价不能为负数" }
        val fx = runCatching { java.math.BigDecimal(rule.fxRateToCny) }.getOrNull()
        require(fx != null && fx > java.math.BigDecimal.ZERO) { "汇率必须为正数" }
        context.dataStore.edit { prefs ->
            val list = decodePriceRulesForWrite(prefs[customPriceRulesKey]).filter { it.ruleId != rule.ruleId } + rule.copy(isCustom = true)
            prefs[customPriceRulesKey] = json.encodeToString(list)
        }
    }

    suspend fun deleteCustomPriceRule(ruleId: String) {
        context.dataStore.edit { prefs ->
            val list = decodePriceRulesForWrite(prefs[customPriceRulesKey]).filter { it.ruleId != ruleId }
            prefs[customPriceRulesKey] = json.encodeToString(list)
        }
    }

    data class PolicySnapshot(
        val mode: AgentPermissionMode,
        val revision: Long,
        val disabledTools: Set<String>,
        val subagentEnabled: Boolean,
        val activeWorkspaceId: String,
        val approvalProfile: String = com.example.dalyoko.harness.ExecutionPolicy.APPROVAL_PROFILE_FOLLOW_MODE,
        val demoModeEnabled: Boolean = false,
    )

    private fun readPolicySnapshot(prefs: androidx.datastore.preferences.core.Preferences): PolicySnapshot {
        val migrated = prefs[policyMigratedKey] ?: false
        val rawProfile = prefs[toolApprovalProfileKey] ?: com.example.dalyoko.harness.ExecutionPolicy.APPROVAL_PROFILE_FOLLOW_MODE
        return PolicySnapshot(
            mode = if (migrated) AgentPermissionMode.fromStorage(prefs[permissionModeKey]) else AgentPermissionMode.CHAT,
            revision = prefs[permissionModeRevisionKey] ?: 0L,
            disabledTools = resolveDisabledTools(prefs[disabledToolsKey], prefs[terminalEnabledKey] ?: false),
            subagentEnabled = prefs[subagentEnabledKey] ?: false,
            activeWorkspaceId = prefs[activeWorkspaceIdKey] ?: "default",
            demoModeEnabled = prefs[demoModeKey] ?: false,
            approvalProfile = if (rawProfile in com.example.dalyoko.harness.ExecutionPolicy.APPROVAL_PROFILE_KEYS) {
                rawProfile
            } else com.example.dalyoko.harness.ExecutionPolicy.APPROVAL_PROFILE_FOLLOW_MODE,
        )
    }

    suspend fun setToolApprovalProfile(profileKey: String) {
        require(profileKey in com.example.dalyoko.harness.ExecutionPolicy.APPROVAL_PROFILE_KEYS) {
            "非法审核档位：$profileKey"
        }
        context.dataStore.edit { prefs ->
            if ((prefs[toolApprovalProfileKey] ?: com.example.dalyoko.harness.ExecutionPolicy.APPROVAL_PROFILE_FOLLOW_MODE) != profileKey) {
                prefs[toolApprovalProfileKey] = profileKey
                prefs[permissionModeRevisionKey] = (prefs[permissionModeRevisionKey] ?: 0L) + 1
            }
        }
    }

    val policyState: Flow<PolicySnapshot> = context.dataStore.data.map { readPolicySnapshot(it) }

    val toolApprovalProfile: Flow<String> = policyState.map { it.approvalProfile }

    suspend fun policySnapshot(): PolicySnapshot = readPolicySnapshot(context.dataStore.data.first())

    val subagentEnabled: Flow<Boolean> = policyState.map { it.subagentEnabled }

    val activeWorkspaceId: Flow<String> = policyState.map { it.activeWorkspaceId }

    suspend fun setSubagentEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            if ((prefs[subagentEnabledKey] ?: false) != enabled) {
                prefs[subagentEnabledKey] = enabled
                prefs[permissionModeRevisionKey] = (prefs[permissionModeRevisionKey] ?: 0L) + 1
            }
        }
    }

    suspend fun setActiveWorkspace(workspaceId: String) {
        context.dataStore.edit { prefs ->
            if ((prefs[activeWorkspaceIdKey] ?: "default") != workspaceId) {
                prefs[activeWorkspaceIdKey] = workspaceId
                prefs[permissionModeRevisionKey] = (prefs[permissionModeRevisionKey] ?: 0L) + 1
            }
        }
    }

    val permissionState: Flow<Pair<AgentPermissionMode, Long>> = policyState.map { it.mode to it.revision }

    val permissionMode: Flow<AgentPermissionMode> = permissionState.map { it.first }

    val permissionModeRevision: Flow<Long> = permissionState.map { it.second }

    suspend fun permissionModeSnapshot(): Pair<AgentPermissionMode, Long> = permissionState.first()

    suspend fun setPermissionMode(mode: AgentPermissionMode) {
        context.dataStore.edit { prefs ->
            val current = AgentPermissionMode.fromStorage(prefs[permissionModeKey])
            val migrated = prefs[policyMigratedKey] ?: false
            if (current != mode || !migrated) {
                prefs[policyMigratedKey] = true
                prefs[permissionModeKey] = mode.storageKey
                prefs[permissionModeRevisionKey] = (prefs[permissionModeRevisionKey] ?: 0L) + 1
            }
        }
    }

    suspend fun setDemoMode(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            if ((prefs[demoModeKey] ?: false) != enabled) {
                prefs[demoModeKey] = enabled
                prefs[permissionModeRevisionKey] = (prefs[permissionModeRevisionKey] ?: 0L) + 1
            }
        }
    }

    suspend fun setDemoConversationIds(ids: Set<String>) {
        context.dataStore.edit { it[demoConversationIdsKey] = ids.toSet() }
    }

    val disabledTools: Flow<Set<String>> = context.dataStore.data.map { preferences ->
        resolveDisabledTools(
            stored = preferences[disabledToolsKey],
            terminalExplicitlyEnabled = preferences[terminalEnabledKey] ?: false,
        )
    }

    suspend fun setDefaultModel(modelId: String) {
        context.dataStore.edit { prefs ->
            val activeId = prefs[activeProviderIdKey] ?: DEEPSEEK_PROFILE_ID
            val custom = if (activeId != DEEPSEEK_PROFILE_ID) {
                decodeCustomForWrite(prefs[providerProfilesKey]).map {
                    if (it.id == activeId) it.copy(defaultModel = modelId) else it
                }
            } else null
            prefs[defaultModelKey] = modelId
            if (custom != null) prefs[providerProfilesKey] = json.encodeToString(custom)
        }
    }

    suspend fun upsertProviderProfile(profile: ProviderProfile) {
        require(profile.id != DEEPSEEK_PROFILE_ID) { "内置 DeepSeek 服务不可覆盖" }
        require(profile.id.matches(PROFILE_ID_REGEX)) { "服务商 ID 无效" }
        val normalized = when (profile.type) {
            ProviderType.ANTHROPIC, ProviderType.OPENAI_COMPAT ->
                profile.copy(baseUrl = ProviderBaseUrlValidator.normalize(profile.baseUrl))
            ProviderType.DEEPSEEK -> profile.copy(baseUrl = BUILT_IN_DEEPSEEK_PROFILE.baseUrl)
        }
        require(normalized.label.isNotBlank()) { "服务商名称不能为空" }
        require(normalized.defaultModel.isNotBlank()) { "默认模型不能为空" }
        context.dataStore.edit { prefs ->
            val existing = decodeCustomForWrite(prefs[providerProfilesKey]).filter { it.id != normalized.id }
            prefs[providerProfilesKey] = json.encodeToString(existing + normalized)
            if ((prefs[activeProviderIdKey] ?: DEEPSEEK_PROFILE_ID) == normalized.id) {
                prefs[defaultModelKey] = normalized.defaultModel
            }
        }
    }

    suspend fun deleteProviderProfile(profileId: String) {
        require(profileId != DEEPSEEK_PROFILE_ID) { "内置 DeepSeek 服务不可删除" }
        context.dataStore.edit { prefs ->
            prefs[providerProfilesKey] = json.encodeToString(decodeCustomForWrite(prefs[providerProfilesKey]).filter { it.id != profileId })
            if (prefs[activeProviderIdKey] == profileId) {
                prefs[activeProviderIdKey] = DEEPSEEK_PROFILE_ID
                prefs[defaultModelKey] = BUILT_IN_DEEPSEEK_PROFILE.defaultModel
            }
        }
    }

    suspend fun selectActiveProvider(profileId: String, model: String) {
        require(model.isNotBlank()) { "默认模型不能为空" }
        context.dataStore.edit { prefs ->
            prefs[activeProviderIdKey] = profileId
            prefs[defaultModelKey] = model
        }
    }

    suspend fun setContextWindowTokens(tokens: Int) {
        require(tokens in ALLOWED_CONTEXT_WINDOWS) { "不支持的上下文窗口档位" }
        context.dataStore.edit { it[contextWindowTokensKey] = tokens }
    }

    suspend fun setPrewarmSummaryEnabled(enabled: Boolean) {
        context.dataStore.edit { it[prewarmSummaryKey] = enabled }
    }

    suspend fun setToolEnabled(toolName: String, enabled: Boolean) {
        context.dataStore.edit { preferences ->
            val explicitlyEnabled = preferences[terminalEnabledKey] ?: false
            val effective = resolveDisabledTools(preferences[disabledToolsKey], explicitlyEnabled)
            preferences[disabledToolsKey] = applyToolEnabled(
                current = effective,
                toolName = toolName,
                enabled = enabled,
            )
            if (toolName == TerminalRunTool.TOOL_NAME) {
                preferences[terminalEnabledKey] = enabled
            }
            preferences[permissionModeRevisionKey] = (preferences[permissionModeRevisionKey] ?: 0L) + 1
        }
    }

    private fun decodeCustom(raw: String?): List<ProviderProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<ProviderProfile>>(raw) }.getOrDefault(emptyList())
            .filter { it.id != DEEPSEEK_PROFILE_ID }
            .distinctBy { it.id }
    }

    private fun decodeCustomForWrite(raw: String?): List<ProviderProfile> {
        if (raw == null) return emptyList()
        if (raw.isBlank()) throw IllegalArgumentException("自定义服务商配置为空字符串（异常值），已拒绝覆盖写入以保护原有配置")
        try {
            return json.decodeFromString<List<ProviderProfile>>(raw)
                .filter { it.id != DEEPSEEK_PROFILE_ID }
                .distinctBy { it.id }
        } catch (e: Exception) {
            throw IllegalArgumentException("自定义服务商配置数据已损坏，已拒绝本次修改以免清空全部服务商（原数据未改动）", e)
        }
    }

    private fun mergeProfiles(raw: String?): List<ProviderProfile> =
        listOf(BUILT_IN_DEEPSEEK_PROFILE) + decodeCustom(raw).filter { it.type != ProviderType.DEEPSEEK }

    companion object {
        const val DEFAULT_MODEL_ID = "deepseek-flash"
        const val DEFAULT_CONTEXT_WINDOW_TOKENS = 128_000
        const val DEFAULT_DAILY_BUDGET_MICROS = 20_000_000L
        const val DEFAULT_TASK_BUDGET_MICROS = 1_000_000L
        const val DEFAULT_TASK_MAX_REQUESTS = 40
        const val DEFAULT_MAX_OUTPUT_TOKENS_BUDGET = 4_096
        val ALLOWED_OUTPUT_TOKEN_BUDGETS = setOf(512, 1024, 2048, 4096, 8192)
        val ALLOWED_CONTEXT_WINDOWS = setOf(32_000, 64_000, 128_000, 200_000)
        private val PROFILE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}$")
        val DEFAULT_DISABLED_TOOLS: Set<String> = ToolCatalog.defaultDisabledTools

        fun resolveDisabledTools(
            stored: Set<String>?,
            terminalExplicitlyEnabled: Boolean,
        ): Set<String> {
            val disabled = (stored ?: emptySet()).toMutableSet()
            disabled.addAll(DEFAULT_DISABLED_TOOLS)
            if (terminalExplicitlyEnabled) {
                disabled.remove(TerminalRunTool.TOOL_NAME)
            }
            return disabled
        }

        fun applyToolEnabled(
            current: Set<String>?,
            toolName: String,
            enabled: Boolean,
        ): Set<String> {
            val disabled = (current ?: emptySet()).toMutableSet()
            if (enabled) {
                disabled.remove(toolName)
            } else {
                disabled.add(toolName)
            }
            return disabled
        }
    }
}
