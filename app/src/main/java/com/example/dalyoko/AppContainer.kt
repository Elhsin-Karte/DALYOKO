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
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
        runCatching { budgetGate.recoverStaleReservations() }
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
        appScope.launch {
            runCatching { persistentTaskScheduler.recoverOnStartup() }
        }
        appScope.launch {
            runCatching { trialManager.recoverOnStartup() }
        }
    }

    val persistentDraftStore: com.example.dalyoko.harness.PersistentDraftStore by lazy {
        com.example.dalyoko.harness.PersistentDraftStore(database.persistentDraftDao())
    }

    val persistentTaskScheduler: com.example.dalyoko.harness.PersistentTaskScheduler by lazy {
        com.example.dalyoko.harness.PersistentTaskScheduler(
            db = database,
            scope = appScope,
            executor = { task -> executeScheduledTask(task) },
            stopper = { cid -> taskCoordinator.stop(cid) },
            onWakeRequested = {
                com.example.dalyoko.harness.PersistentTaskScheduler.scheduleSystemWakeUp(context)
            },
        )
    }

    val runAcceptanceManager: com.example.dalyoko.harness.RunAcceptanceManager by lazy {
        com.example.dalyoko.harness.RunAcceptanceManager(
            db = database,
            workspaceProvider = { preferDemo ->
                if (preferDemo) com.example.dalyoko.harness.WorkspaceFiles.demoWorkspace()
                else com.example.dalyoko.harness.WorkspaceFiles.appWorkspace()
            },
            runMissingExecutor = { plan -> executeMissingItemsRun(plan) },
        )
    }

    private suspend fun executeMissingItemsRun(plan: com.example.dalyoko.harness.TurnPlan): com.example.dalyoko.harness.MissingRunExecOutcome {
        val cid = plan.conversationId
        if (!taskCoordinator.start(plan)) {
            return com.example.dalyoko.harness.MissingRunExecOutcome("FAILED", error = "补缺启动被拒绝（当前会话已有任务运行或内容过长）")
        }
        val runId = taskCoordinator.tasks.value[cid]?.runId
        val finished = try {
            kotlinx.coroutines.withTimeoutOrNull(600_000L) {
                while (taskCoordinator.busy(cid)) kotlinx.coroutines.delay(300)
                true
            } ?: false
        } catch (c: kotlinx.coroutines.CancellationException) {
            taskCoordinator.stop(cid)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                    while (taskCoordinator.busy(cid)) kotlinx.coroutines.delay(100)
                    true
                }
            }
            throw c
        }
        if (!finished) {
            taskCoordinator.stop(cid)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                    while (taskCoordinator.busy(cid)) kotlinx.coroutines.delay(100)
                    true
                }
            }
            return com.example.dalyoko.harness.MissingRunExecOutcome("RESULT_UNKNOWN", runId, "补缺超时已停止，结果待核对，不自动重跑")
        }
        val run = runId?.let { database.agentRunDao().get(it) }
        return com.example.dalyoko.harness.MissingRunExecOutcome(run?.status ?: "FAILED", runId, run?.error)
    }

    val trialManager: com.example.dalyoko.harness.trial.TrialManager by lazy {
        com.example.dalyoko.harness.trial.TrialManager(
            db = database,
            scope = appScope,
            baseWorkspaceProvider = { com.example.dalyoko.harness.WorkspaceFiles.appWorkspace() },
            runBranchExecutor = { branch, plan, trialWs -> executeTrialBranchRun(branch, plan, trialWs) },
            trialWorkRootProvider = { java.io.File(context.cacheDir, "trial-work") },
            trialResultRootProvider = { java.io.File(context.filesDir, "trial-results") },
            profileIdProvider = { activeProfile.value.id },
            modelProvider = { activeProfile.value.defaultModel },
            demoWorkspaceProvider = { com.example.dalyoko.harness.WorkspaceFiles.demoWorkspace() },
            demoModeProvider = { isDemoModeActive() },
        )
    }

    private suspend fun executeTrialBranchRun(
        branch: com.example.dalyoko.data.local.TrialBranchEntity,
        plan: com.example.dalyoko.harness.TurnPlan,
        trialWs: com.example.dalyoko.harness.WorkspaceFiles,
    ): com.example.dalyoko.harness.trial.BranchExecResult {
        val cid = branch.trialConversationId
        if (!taskCoordinator.start(plan)) {
            return com.example.dalyoko.harness.trial.BranchExecResult(
                com.example.dalyoko.data.local.TrialStatuses.FAILED, error = "试做分支启动被拒绝（已有运行中任务或分支冲突）",
            )
        }
        val runId = taskCoordinator.tasks.value[cid]?.runId
        val finished = try {
            kotlinx.coroutines.withTimeoutOrNull(600_000L) {
                while (taskCoordinator.busy(cid)) kotlinx.coroutines.delay(300)
                true
            } ?: false
        } catch (c: kotlinx.coroutines.CancellationException) {
            taskCoordinator.stop(cid)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                    while (taskCoordinator.busy(cid)) kotlinx.coroutines.delay(100)
                    true
                }
            }
            throw c
        }
        if (!finished) {
            taskCoordinator.stop(cid)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                    while (taskCoordinator.busy(cid)) kotlinx.coroutines.delay(100)
                    true
                }
            }
            return com.example.dalyoko.harness.trial.BranchExecResult(
                com.example.dalyoko.data.local.TrialStatuses.RESULT_REVIEW, runId, "", "试做运行超时已停止，结果待核对",
            )
        }
        val run = runId?.let { database.agentRunDao().get(it) }
        val lastMsg = runId?.let { rid ->
            database.messageDao().getByConversation(cid).filter {
                it.runId == rid && it.role == com.example.dalyoko.data.local.MessageRoles.ASSISTANT &&
                    it.status == "COMPLETED" && it.content.isNotBlank() &&
                    com.example.dalyoko.data.local.decodeToolCalls(it.toolCallsJson).isEmpty()
            }.lastOrNull()
        }
        return when {
            run?.status == com.example.dalyoko.data.local.RunStatuses.COMPLETED ->
                com.example.dalyoko.harness.trial.BranchExecResult(
                    com.example.dalyoko.data.local.TrialStatuses.COMPLETED, runId, lastMsg?.content.orEmpty(),
                )
            run?.status in setOf(com.example.dalyoko.data.local.RunStatuses.CANCELLED, com.example.dalyoko.data.local.RunStatuses.INTERRUPTED) ->
                com.example.dalyoko.harness.trial.BranchExecResult(
                    com.example.dalyoko.data.local.TrialStatuses.STOPPED, runId, lastMsg?.content.orEmpty(), run?.error,
                )
            run?.status == com.example.dalyoko.data.local.RunStatuses.FAILED && (run.error?.contains("预算") == true || run.error?.contains("budget", true) == true) ->
                com.example.dalyoko.harness.trial.BranchExecResult(
                    com.example.dalyoko.data.local.TrialStatuses.BUDGET_STOPPED, runId, lastMsg?.content.orEmpty(), run.error,
                )
            else -> com.example.dalyoko.harness.trial.BranchExecResult(
                com.example.dalyoko.data.local.TrialStatuses.FAILED, runId, lastMsg?.content.orEmpty(), run?.error ?: "试做运行失败",
            )
        }
    }

    private suspend fun executeScheduledTask(task: com.example.dalyoko.data.local.ScheduledTaskEntity): com.example.dalyoko.harness.TaskRunOutcome {
        val cid = task.conversationId
        if (taskCoordinator.busy(cid)) {
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, reason = "当前会话正有任务运行，未切换分支或重复启动",
            )
        }
        val initialConv = database.conversationDao().get(cid)
            ?: return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, reason = "任务所属会话已不存在，保留待核对状态",
            )
        if (task.branchLeafId != null && initialConv.currentLeafId != task.branchLeafId) {
            database.conversationDao().updateLeaf(cid, task.branchLeafId, System.currentTimeMillis())
            val nowConv = database.conversationDao().get(cid)
            if (nowConv?.currentLeafId != task.branchLeafId) {
                return com.example.dalyoko.harness.TaskRunOutcome(
                    com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, reason = "任务绑定的分支位置已变化，未自动切换分支执行",
                )
            }
        }
        val conv = database.conversationDao().get(cid) ?: initialConv
        val allRows = repository.getAllMessages(cid)
        val allFiles = database.attachmentDao().getByConversation(cid)
        val durableRoot = java.io.File(context.filesDir, "scheduled-drafts").canonicalFile
        val refsArr = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(task.attachmentRefsJson) as? kotlinx.serialization.json.JsonArray
        }.getOrNull()
        val chosenDrafts = ArrayList<com.example.dalyoko.data.local.AttachmentEntity>()
        val missingRefs = ArrayList<String>()
        if (refsArr != null) {
            for (el in refsArr) {
                when (el) {
                    is kotlinx.serialization.json.JsonPrimitive -> {
                        val found = allFiles.firstOrNull { it.id == el.content }
                        if (found != null) chosenDrafts += found else missingRefs += el.content
                    }
                    is kotlinx.serialization.json.JsonObject -> {
                        val name = (el["fileName"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "附件"
                        val path = (el["localPath"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                        val size = (el["sizeBytes"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: -1L
                        val isImg = (el["isImage"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
                        val mime = (el["mimeType"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "application/octet-stream"
                        val f = path?.let { runCatching { java.io.File(it).canonicalFile }.getOrNull() }
                        val inside = f != null && f.path.startsWith(durableRoot.path + java.io.File.separator)
                        if (f == null || !inside || !f.isFile || (size >= 0L && f.length() != size)) {
                            missingRefs += name
                        } else {
                            val attId = (el["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                                ?.takeIf { it.isNotBlank() } ?: java.util.UUID.randomUUID().toString()
                            chosenDrafts += com.example.dalyoko.data.local.AttachmentEntity(
                                id = attId, conversationId = cid, messageId = "", fileId = attId,
                                fileName = name, mimeType = mime, sizeBytes = f.length(), localPath = f.absolutePath,
                                isImage = isImg, createdAt = System.currentTimeMillis(),
                            )
                        }
                    }
                    else -> Unit
                }
            }
        }
        if (missingRefs.isNotEmpty()) {
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN,
                reason = "任务附件缺失或路径无效（${missingRefs.take(3).joinToString("、")}），未静默丢弃附件执行，请核对后重试",
            )
        }
        val mode = com.example.dalyoko.harness.AgentPermissionMode.fromStorage(task.permissionMode)
        val basePlan = try {
            com.example.dalyoko.harness.planTurn(
                id = cid, conversation = conv, all = allRows, attachments = allFiles,
                text = task.draftText, drafts = chosenDrafts,
                model = task.model.ifBlank { activeProfile.value.defaultModel },
                thinking = "auto", taskMode = mode != com.example.dalyoko.harness.AgentPermissionMode.CHAT,
                permissionMode = mode, providerProfileId = task.providerProfileId,
            )
        } catch (e: Exception) {
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, reason = e.message ?: "任务上下文校验未通过",
            )
        }
        val groupKeys = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(task.toolGroupsJson)
                .let { it as? kotlinx.serialization.json.JsonArray }
                ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        val whitelist = if (groupKeys.isNotEmpty()) com.example.dalyoko.harness.ContextToolGroups.namesFor(groupKeys) else null
        val plan = basePlan.copy(toolWhitelist = whitelist)
        if (!taskCoordinator.start(plan)) {
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, reason = "当前会话正有任务运行，未重复启动",
            )
        }
        val runId = taskCoordinator.tasks.value[cid]?.runId
        val finished = try {
            kotlinx.coroutines.withTimeoutOrNull(600_000L) {
                while (taskCoordinator.busy(cid)) kotlinx.coroutines.delay(300)
                true
            } ?: false
        } catch (c: kotlinx.coroutines.CancellationException) {
            taskCoordinator.stop(cid)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                    while (taskCoordinator.busy(cid)) kotlinx.coroutines.delay(100)
                    true
                }
            }
            throw c
        }
        if (!finished) {
            taskCoordinator.stop(cid)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                    while (taskCoordinator.busy(cid)) kotlinx.coroutines.delay(100)
                    true
                }
            }
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, runId, reason = "执行超时未确认完成，已停止并转结果待核对，不自动重跑",
            )
        }
        val finalRun = runId?.let { database.agentRunDao().get(it) }
        if (finalRun == null) {
            val taskState = taskCoordinator.tasks.value[cid]
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, null,
                reason = "本次运行未生成持久化记录（${taskState?.error ?: "提交前校验未通过"}），结果待核对；绝不冒用历史运行结果",
            )
        }
        val status = finalRun.status
        return when {
            status == com.example.dalyoko.data.local.RunStatuses.COMPLETED -> {
                val nodeId = database.messageDao().getByConversation(cid)
                    .filter { it.runId == finalRun.id && it.role == com.example.dalyoko.data.local.MessageRoles.ASSISTANT && it.status == "COMPLETED" && com.example.dalyoko.data.local.decodeToolCalls(it.toolCallsJson).isEmpty() }
                    .lastOrNull()?.id
                com.example.dalyoko.harness.TaskRunOutcome(com.example.dalyoko.harness.TaskRunOutcome.COMPLETED, finalRun.id, nodeId)
            }
            status == com.example.dalyoko.data.local.RunStatuses.CANCELLED || status == com.example.dalyoko.data.local.RunStatuses.INTERRUPTED ->
                com.example.dalyoko.harness.TaskRunOutcome(com.example.dalyoko.harness.TaskRunOutcome.INTERRUPTED, runId, reason = "任务运行被取消或中断")
            status == com.example.dalyoko.data.local.RunStatuses.FAILED && finalRun.error?.contains("预算") == true ->
                com.example.dalyoko.harness.TaskRunOutcome(com.example.dalyoko.harness.TaskRunOutcome.BUDGET_EXCEEDED, runId, reason = finalRun.error)
            else -> com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, runId, reason = finalRun.error ?: "运行结果待核对，不自动重跑扣费",
            )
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
