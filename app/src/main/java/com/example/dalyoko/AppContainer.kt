package com.example.dalyoko

import android.content.Context
import androidx.room.withTransaction
import com.example.dalyoko.data.AnthropicApi
import com.example.dalyoko.data.AnthropicModelProvider
import com.example.dalyoko.data.ApiKeyStore
import com.example.dalyoko.data.BUILT_IN_DEEPSEEK_PROFILE
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.DeepSeekModelProvider
import com.example.dalyoko.data.DemoArchiveSeeder
import com.example.dalyoko.data.ProviderBaseUrlValidator
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.WireDialect
import com.example.dalyoko.data.importer.DeepSeekExportImporter
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.HarnessRepository
import com.example.dalyoko.harness.DemoChatModelProvider
import com.example.dalyoko.harness.DemoShowcaseTool
import com.example.dalyoko.harness.ModelProvider
import com.example.dalyoko.harness.TaskCoordinator
import com.example.dalyoko.harness.ToolCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl

class AppContainer(val context: Context, val database: AppDatabase = AppDatabase.build(context)) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val httpClient = DeepSeekApi.defaultHttpClient()
    val apiKeyStore = ApiKeyStore(context)
    val settingsStore = SettingsStore(context)
    val budgetGate: com.example.dalyoko.data.budget.BudgetGate by lazy {
        com.example.dalyoko.data.budget.BudgetGate(
            store = com.example.dalyoko.data.budget.RoomBudgetStore(database),
            configProvider = { settingsStore.budgetConfigSnapshot() },
        )
    }
    val deepSeekApi: DeepSeekApi by lazy { DeepSeekApi(httpClient, budgetGate = budgetGate) }

    @Volatile
    private var demoModeActive: Boolean = false

    @Volatile
    private var profilesById: Map<String, ProviderProfile> = mapOf(DEEPSEEK_PROFILE_ID to BUILT_IN_DEEPSEEK_PROFILE)

    val activeProfile: StateFlow<ProviderProfile> =
        settingsStore.activeProfile.stateIn(appScope, SharingStarted.Eagerly, BUILT_IN_DEEPSEEK_PROFILE)

    val recovered = appScope.async {
        database.withTransaction {
            database.agentRunDao().interruptActive(System.currentTimeMillis())
            database.messageDao().interruptStreaming()
        }
        runCatching {
            com.example.dalyoko.harness.FileOperationRecovery(database).recover()
        }
    }

    init {
        appScope.launch {
            settingsStore.demoModeEnabled.collect { demoModeActive = it }
        }
        appScope.launch {
            settingsStore.providerProfiles.collect { list ->
                profilesById = list.associateBy { it.id }
            }
        }
    }

    fun profileForIdOrNull(id: String): ProviderProfile? =
        profilesById[id] ?: if (id == DEEPSEEK_PROFILE_ID) BUILT_IN_DEEPSEEK_PROFILE else null

    fun isDemoModeActive(): Boolean = demoModeActive

    val sendSnapshotManager: com.example.dalyoko.harness.SendSnapshotManager by lazy {
        com.example.dalyoko.harness.SendSnapshotManager(this)
    }

    suspend fun saveProfile(profile: ProviderProfile) {
        require(profile.id != DEEPSEEK_PROFILE_ID) { "内置 DeepSeek 服务参数不可修改" }
        val normalized = when (profile.type) {
            ProviderType.OPENAI_COMPAT, ProviderType.ANTHROPIC ->
                profile.copy(baseUrl = ProviderBaseUrlValidator.normalize(profile.baseUrl))
            ProviderType.DEEPSEEK -> profile.copy(baseUrl = BUILT_IN_DEEPSEEK_PROFILE.baseUrl)
        }
        settingsStore.upsertProviderProfile(normalized)
        profilesById = settingsStore.providerProfiles.first().associateBy { it.id }
    }

    suspend fun deleteProfile(profileId: String) {
        require(profileId != DEEPSEEK_PROFILE_ID) { "内置 DeepSeek 服务不可删除" }
        val wasActive = activeProfile.value.id == profileId
        settingsStore.deleteProviderProfile(profileId)
        apiKeyStore.clear(profileId)
        profilesById = settingsStore.providerProfiles.first().associateBy { it.id }
        if (wasActive) selectProfile(DEEPSEEK_PROFILE_ID)
    }

    suspend fun selectProfile(profileId: String) {
        val profile = profilesById[profileId]
            ?: settingsStore.providerProfiles.first().firstOrNull { it.id == profileId }
            ?: throw IllegalArgumentException("未找到该服务商配置")
        settingsStore.selectActiveProvider(profile.id, profile.defaultModel)
    }

    fun buildModelProvider(profile: ProviderProfile, apiKey: String, model: String, thinking: String): ModelProvider =
        when (profile.type) {
            ProviderType.DEEPSEEK -> DeepSeekModelProvider(deepSeekApi, apiKey, model, thinking)
            ProviderType.OPENAI_COMPAT -> DeepSeekModelProvider(
                DeepSeekApi(httpClient, profile.baseUrl.toHttpUrl(), WireDialect.OPENAI_COMPAT, budgetGate),
                apiKey, model, thinking,
            )
            ProviderType.ANTHROPIC -> AnthropicModelProvider(
                AnthropicApi(httpClient, profile.baseUrl.toHttpUrl(), budgetGate),
                apiKey, model, thinking,
            )
        }

    suspend fun listModelsFor(profile: ProviderProfile, apiKey: String): List<String> = when (profile.type) {
        ProviderType.DEEPSEEK -> deepSeekApi.listModels(apiKey)
        ProviderType.OPENAI_COMPAT -> DeepSeekApi(httpClient, profile.baseUrl.toHttpUrl(), WireDialect.OPENAI_COMPAT).listModels(apiKey)
        ProviderType.ANTHROPIC -> AnthropicApi(httpClient, profile.baseUrl.toHttpUrl()).listModels(apiKey)
    }

    val repository = HarnessRepository(database)
    val deepSeekImporter = DeepSeekExportImporter(context, database, settingsStore)
    val demoArchiveSeeder: DemoArchiveSeeder by lazy { DemoArchiveSeeder(database, settingsStore) }
    val taskCoordinator: TaskCoordinator by lazy {
        TaskCoordinator(
            container = this,
            scope = appScope,
            provider = { key, plan ->
                if (demoModeActive) {
                    DemoChatModelProvider()
                } else {
                    val profile = profileForIdOrNull(plan.providerProfileId)
                        ?: throw IllegalStateException("所选服务商配置不存在，已阻止发送")
                    buildModelProvider(profile, key, plan.actualModel, plan.thinking)
                }
            },
            loadKey = {
                if (demoModeActive) "offline-demo-mode" else apiKeyStore.load()
            },
            tools = {
                if (demoModeActive) ToolCatalog.tools + DemoShowcaseTool else ToolCatalog.tools
            },
            loadKeyForProfile = { pid ->
                if (demoModeActive) "offline-demo-mode" else apiKeyStore.load(pid)
            },
            profileProvider = { pid -> profileForIdOrNull(pid) },
        )
    }
}
