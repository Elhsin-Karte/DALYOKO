package com.example.dalyoko

import com.example.dalyoko.harness.withCheckpointAttachmentSelection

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
import com.example.dalyoko.extension.extensionDataStore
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

    private val initialSettingsReady = kotlinx.coroutines.CompletableDeferred<Unit>()
    private val startupRecoveryDone = kotlinx.coroutines.CompletableDeferred<Unit>()

    @Volatile
    private var demoModeActive: Boolean = false

    @Volatile
    private var profilesById: Map<String, ProviderProfile> = mapOf(DEEPSEEK_PROFILE_ID to BUILT_IN_DEEPSEEK_PROFILE)

    val activeProfile: StateFlow<ProviderProfile> =
        settingsStore.activeProfile.stateIn(appScope, SharingStarted.Eagerly, BUILT_IN_DEEPSEEK_PROFILE)

    val recovered = appScope.async {
        runCatching {
            com.example.dalyoko.data.backup.FullMigrationEngine.recoverInterruptedDefaultWorkspaceWithProbe(context.filesDir) { expectedPks ->
                com.example.dalyoko.data.backup.FullMigrationEngine.probeMigrationCommitState(database, expectedPks)
            }
        }
        database.withTransaction {
            database.agentRunDao().interruptActive(System.currentTimeMillis())
            database.messageDao().interruptStreaming()
            // A02 non-destructive legacy repair: detach cross-conversation parent pointers inside trial branch conversations.
            // Origin lineage remains in trial_groups/trial_branches; message content and rows are never deleted.
            database.openHelper.writableDatabase.execSQL(
                """
                UPDATE messages SET parentId = NULL
                WHERE id IN (
                    SELECT m.id FROM messages m
                    INNER JOIN trial_branches tb ON m.conversationId = tb.trialConversationId
                    WHERE m.parentId IS NOT NULL
                      AND NOT EXISTS (SELECT 1 FROM messages p WHERE p.id = m.parentId AND p.conversationId = m.conversationId)
                )
                """.trimIndent(),
            )
        }
        runCatching { budgetGate.recoverStaleReservations() }
        runCatching {
            com.example.dalyoko.harness.FileOperationRecovery(database).recover()
        }
    }

    init {
        val pendingFirstEmissions = java.util.concurrent.atomic.AtomicInteger(2)
        appScope.launch {
            settingsStore.demoModeEnabled.collect {
                demoModeActive = it
                if (pendingFirstEmissions.decrementAndGet() == 0) initialSettingsReady.complete(Unit)
            }
        }
        appScope.launch {
            settingsStore.providerProfiles.collect { list ->
                profilesById = list.associateBy { it.id }
                if (pendingFirstEmissions.decrementAndGet() == 0) initialSettingsReady.complete(Unit)
            }
        }
        appScope.launch {
            try {
                recovered.await()
                runCatching { initialSettingsReady.await() }
                runCatching { persistentTaskScheduler.recoverOnStartup() }
                runCatching { trialManager.recoverOnStartup() }
            } finally {
                startupRecoveryDone.complete(Unit)
            }
        }
    }

    internal suspend fun awaitStartupRecoveryForTest() {
        startupRecoveryDone.await()
    }

    val persistentDraftStore: com.example.dalyoko.harness.PersistentDraftStore by lazy {
        com.example.dalyoko.harness.PersistentDraftStore(database.persistentDraftDao())
    }

    val chatQueueDrainer: com.example.dalyoko.harness.ChatQueueDrainer by lazy {
        com.example.dalyoko.harness.ChatQueueDrainer(container = this, scope = appScope)
    }

    val persistentTaskScheduler: com.example.dalyoko.harness.PersistentTaskScheduler by lazy {
        com.example.dalyoko.harness.PersistentTaskScheduler(
            db = database,
            scope = appScope,
            executor = { task -> executeScheduledTask(task) },
            // Cancelling this task's executor already calls stopIfCurrent(cid, runId).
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
            currentPermissionModeProvider = { settingsStore.policySnapshot().mode },
            demoModeActiveProvider = { isDemoModeActive() },
        )
    }

    private suspend fun executeMissingItemsRun(plan: com.example.dalyoko.harness.TurnPlan): com.example.dalyoko.harness.MissingRunExecOutcome {
        val cid = plan.conversationId
        val runId = taskCoordinator.startWithRunId(plan)
            ?: return com.example.dalyoko.harness.MissingRunExecOutcome("START_REJECTED", null, "补缺启动被拒绝（当前会话已有任务运行、离线演示环境已切换或内容过长），未发起模型请求")
        val finished = try {
            taskCoordinator.awaitRun(runId, 600_000L)
        } catch (c: kotlinx.coroutines.CancellationException) {
            taskCoordinator.stopIfCurrent(cid, runId)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { taskCoordinator.awaitRun(runId, 20_000L) }
            throw c
        }
        if (!finished) {
            taskCoordinator.stopIfCurrent(cid, runId)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { taskCoordinator.awaitRun(runId, 20_000L) }
            return com.example.dalyoko.harness.MissingRunExecOutcome("RESULT_UNKNOWN", runId, "补缺超时已停止，结果待核对，不自动重跑")
        }
        val run = database.agentRunDao().get(runId)
        // Start accepted but commit failed before run row persisted -> model never called, do not count failure.
        if (run == null) {
            val stateErr = taskCoordinator.tasks.value[cid]?.error
            val st = if (com.example.dalyoko.data.budget.isBudgetRelatedErrorText(stateErr)) "BUDGET_BLOCKED" else "START_REJECTED"
            return com.example.dalyoko.harness.MissingRunExecOutcome(st, runId, stateErr ?: "补缺提交前校验未通过，未发起模型调用")
        }
        val mappedStatus = when {
            run.status == com.example.dalyoko.data.local.RunStatuses.FAILED &&
                com.example.dalyoko.data.budget.isBudgetRelatedErrorText(run.error) -> "BUDGET_BLOCKED"
            run.status == com.example.dalyoko.data.local.RunStatuses.CANCELLED ||
                run.status == com.example.dalyoko.data.local.RunStatuses.INTERRUPTED -> "CANCELLED"
            else -> run.status
        }
        return com.example.dalyoko.harness.MissingRunExecOutcome(mappedStatus, runId, run.error)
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
            baseUrlProvider = { pid -> profileForIdOrNull(pid)?.baseUrl.orEmpty() },
            credentialVersionProvider = { pid -> apiKeyStore.credentialVersion(pid) },
        )
    }

    private suspend fun executeTrialBranchRun(
        branch: com.example.dalyoko.data.local.TrialBranchEntity,
        plan: com.example.dalyoko.harness.TurnPlan,
        trialWs: com.example.dalyoko.harness.WorkspaceFiles,
    ): com.example.dalyoko.harness.trial.BranchExecResult {
        val cid = branch.trialConversationId
        val runId = taskCoordinator.startWithRunId(plan)
            ?: return com.example.dalyoko.harness.trial.BranchExecResult(
                com.example.dalyoko.data.local.TrialStatuses.FAILED, error = "试做分支启动被拒绝（已有运行中任务、环境已切换或分支冲突）",
            )
        val finished = try {
            taskCoordinator.awaitRun(runId, 600_000L)
        } catch (c: kotlinx.coroutines.CancellationException) {
            taskCoordinator.stopIfCurrent(cid, runId)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { taskCoordinator.awaitRun(runId, 20_000L) }
            throw c
        }
        if (!finished) {
            taskCoordinator.stopIfCurrent(cid, runId)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { taskCoordinator.awaitRun(runId, 20_000L) }
            return com.example.dalyoko.harness.trial.BranchExecResult(
                com.example.dalyoko.data.local.TrialStatuses.RESULT_REVIEW, runId, "", "试做运行超时已停止，结果待核对",
            )
        }
        val run = database.agentRunDao().get(runId)
        val lastMsg = database.messageDao().getByConversation(cid).filter {
            it.runId == runId && it.role == com.example.dalyoko.data.local.MessageRoles.ASSISTANT &&
                it.status == "COMPLETED" && it.content.isNotBlank() &&
                com.example.dalyoko.data.local.decodeToolCalls(it.toolCallsJson).isEmpty()
        }.lastOrNull()
        return when {
            run?.status == com.example.dalyoko.data.local.RunStatuses.COMPLETED ->
                com.example.dalyoko.harness.trial.BranchExecResult(
                    com.example.dalyoko.data.local.TrialStatuses.COMPLETED, runId, lastMsg?.content.orEmpty(),
                )
            run?.status in setOf(com.example.dalyoko.data.local.RunStatuses.CANCELLED, com.example.dalyoko.data.local.RunStatuses.INTERRUPTED) ->
                com.example.dalyoko.harness.trial.BranchExecResult(
                    com.example.dalyoko.data.local.TrialStatuses.STOPPED, runId, lastMsg?.content.orEmpty(), run?.error,
                )
            run?.status == com.example.dalyoko.data.local.RunStatuses.FAILED && com.example.dalyoko.data.budget.isBudgetRelatedErrorText(run.error) ->
                com.example.dalyoko.harness.trial.BranchExecResult(
                    com.example.dalyoko.data.local.TrialStatuses.BUDGET_STOPPED, runId, lastMsg?.content.orEmpty(), run.error,
                )
            else -> com.example.dalyoko.harness.trial.BranchExecResult(
                com.example.dalyoko.data.local.TrialStatuses.FAILED, runId, lastMsg?.content.orEmpty(), run?.error ?: "试做运行失败",
            )
        }
    }

    internal suspend fun executeScheduledTask(task: com.example.dalyoko.data.local.ScheduledTaskEntity): com.example.dalyoko.harness.TaskRunOutcome {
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
        // Tasks execute on their pinned providerProfileId (never reroute to current activeProfile);
        // snapshot admit below validates frozen provider/credential/env consistency before any model request.
        val allRows = repository.getAllMessages(cid)
        val allFiles = database.attachmentDao().getByConversation(cid)

        // Bug 25: strict attachment refs decoding — [] is valid empty; any corrupt JSON / wrong root / bad element pauses before start.
        val refs = try {
            com.example.dalyoko.harness.ScheduledTaskPayloadCodec.parseAttachmentRefsStrict(task.attachmentRefsJson)
        } catch (e: Exception) {
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN,
                reason = "定时任务附件清单 JSON 损坏或格式非法（${e.message?.take(100)}），已暂停任务未启动模型，请核对附件后重试",
            )
        }

        val durableRoot = java.io.File(context.filesDir, "scheduled-drafts").canonicalFile
        val chosenDrafts = ArrayList<com.example.dalyoko.data.local.AttachmentEntity>()
        val missingRefs = ArrayList<String>()
        for (ref in refs) {
            when (ref) {
                is com.example.dalyoko.harness.ScheduledAttachmentSpec.RefById -> {
                    val found = allFiles.firstOrNull { it.id == ref.id }
                    if (found != null) chosenDrafts += found else missingRefs += ref.id
                }
                is com.example.dalyoko.harness.ScheduledAttachmentSpec.DurableCopy -> {
                    val f = runCatching { java.io.File(ref.localPath).canonicalFile }.getOrNull()
                    val inside = f != null && f.path.startsWith(durableRoot.path + java.io.File.separator)
                    if (f == null || !inside || !f.isFile || f.length() != ref.sizeBytes) {
                        missingRefs += ref.fileName
                    } else {
                        val attId = ref.id ?: java.util.UUID.randomUUID().toString()
                        chosenDrafts += com.example.dalyoko.data.local.AttachmentEntity(
                            id = attId, conversationId = cid, messageId = "", fileId = attId,
                            fileName = ref.fileName, mimeType = ref.mimeType, sizeBytes = f.length(), localPath = f.absolutePath,
                            isImage = ref.isImage, createdAt = System.currentTimeMillis(),
                        )
                    }
                }
            }
        }
        if (missingRefs.isNotEmpty()) {
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN,
                reason = "任务附件缺失或路径无效（${missingRefs.take(3).joinToString("、")}），未静默丢弃附件执行，请核对后重试",
            )
        }

        // Bug 26: three-state ToolScope — Invalid stops task instead of widening to null (unrestricted).
        val whitelist: Set<String>? = when (val ts = com.example.dalyoko.harness.ScheduledTaskPayloadCodec.parseToolScope(task.toolGroupsJson)) {
            is com.example.dalyoko.harness.ToolScope.Invalid -> {
                return com.example.dalyoko.harness.TaskRunOutcome(
                    com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN,
                    reason = "定时任务工具组配置 JSON 损坏或非法（${ts.reason}），已拒绝执行（未退化为全部工具权限），请修正后重试",
                )
            }
            com.example.dalyoko.harness.ToolScope.Unrestricted -> null
            is com.example.dalyoko.harness.ToolScope.Restricted -> ts.names
        }

        // Bug 28: never call updateLeaf before validation; build plan against bound branch on an in-memory copy and preserve user browsing leaf.
        val targetBranchLeaf = task.branchLeafId ?: initialConv.currentLeafId
        if (task.branchLeafId != null && allRows.none { it.id == targetBranchLeaf }) {
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN,
                reason = "任务绑定的分支节点已不存在，未切换分支执行",
            )
        }
        val snapForExec = task.snapshotId?.let { sid -> database.sendSnapshotDao().get(sid) }
        if (task.branchLeafId != null && snapForExec != null && snapForExec.expectedLeaf != null && snapForExec.expectedLeaf != task.branchLeafId) {
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN,
                reason = "任务绑定分支与已确认快照分支不一致，未执行模型请求，请核对分支后重新绑定",
            )
        }
        if (task.snapshotId != null) {
            if (snapForExec == null || snapForExec.providerProfileId != task.providerProfileId || snapForExec.model != task.model) {
                return com.example.dalyoko.harness.TaskRunOutcome(
                    com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN,
                    reason = "持久任务绑定的发送快照缺失或模型/服务商记录不一致，未启动模型请求，请核对任务环境",
                )
            }
            // T20 semantics (consistent with README and T20 tests): snapshot-backed tasks call admit with default
            // checkActiveProfile=true, so switching active provider or changing bound provider config/credential/demo/policy
            // pauses with RESULT_UNKNOWN (0 agent_runs, task stays PENDING_CONFIRM). Tasks with snapshotId == null skip this
            // block and execute on task.providerProfileId (their bound provider) without requiring active-provider equality.
            val admitRes = sendSnapshotManager.admit(snapForExec.id, fixedBranchAnchor = true)
            if (!admitRes.ok) {
                return com.example.dalyoko.harness.TaskRunOutcome(
                    com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN,
                    reason = "持久任务发送环境变化，未执行（未发起模型请求）：${admitRes.reason ?: "环境核对未通过"}",
                )
            }
        }
        val plan = try {
            buildScheduledExecutionTurnPlan(task, chosenDrafts, whitelist)
        } catch (e: Exception) {
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, reason = e.message ?: "任务上下文校验未通过",
            )
        }
        val runId = taskCoordinator.startWithRunId(plan)
            ?: return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, reason = "当前会话正有任务运行或分支已变化，未重复启动",
            )
        val finished = try {
            taskCoordinator.awaitRun(runId, 600_000L)
        } catch (c: kotlinx.coroutines.CancellationException) {
            taskCoordinator.stopIfCurrent(cid, runId)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { taskCoordinator.awaitRun(runId, 15_000L) }
            throw c
        }
        if (!finished) {
            taskCoordinator.stopIfCurrent(cid, runId)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { taskCoordinator.awaitRun(runId, 15_000L) }
            return com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, runId, reason = "执行超时未确认完成，已停止并转结果待核对，不自动重跑",
            )
        }
        val finalRun = database.agentRunDao().get(runId)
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
                val nodeId = com.example.dalyoko.harness.finalScheduledAnswer(database, cid, finalRun.id)
                if (nodeId == null) com.example.dalyoko.harness.TaskRunOutcome(
                    com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, finalRun.id,
                    reason = "本次运行没有可确认的最终回答，请先核对已有结果。",
                ) else com.example.dalyoko.harness.TaskRunOutcome(com.example.dalyoko.harness.TaskRunOutcome.COMPLETED, finalRun.id, nodeId)
            }
            status == com.example.dalyoko.data.local.RunStatuses.CANCELLED || status == com.example.dalyoko.data.local.RunStatuses.INTERRUPTED ->
                com.example.dalyoko.harness.TaskRunOutcome(com.example.dalyoko.harness.TaskRunOutcome.INTERRUPTED, runId, reason = "任务运行被取消或中断")
            status == com.example.dalyoko.data.local.RunStatuses.FAILED && com.example.dalyoko.data.budget.isBudgetRelatedErrorText(finalRun.error) ->
                com.example.dalyoko.harness.TaskRunOutcome(com.example.dalyoko.harness.TaskRunOutcome.BUDGET_EXCEEDED, runId, reason = finalRun.error)
            else -> com.example.dalyoko.harness.TaskRunOutcome(
                com.example.dalyoko.harness.TaskRunOutcome.RESULT_UNKNOWN, runId, reason = finalRun.error ?: "运行结果待核对，不自动重跑扣费",
            )
        }
    }

    internal suspend fun buildScheduledExecutionTurnPlan(
        task: com.example.dalyoko.data.local.ScheduledTaskEntity,
        chosenDrafts: List<com.example.dalyoko.data.local.AttachmentEntity>,
        whitelist: Set<String>?,
    ): com.example.dalyoko.harness.TurnPlan {
        val cid = task.conversationId
        val initialConv = database.conversationDao().get(cid)
            ?: throw IllegalArgumentException("任务所属会话已不存在")
        val allRows = repository.getAllMessages(cid)
        val allFiles = database.attachmentDao().getByConversation(cid)
        // N64: branchLeafId == null on a fixed-bound task means FIXED_ROOT (empty history at creation), never follow current leaf.
        val targetBranchLeaf = task.branchLeafId
        val snapForExec = task.snapshotId?.let { sid -> database.sendSnapshotDao().get(sid) }
        val plan = if (snapForExec != null) {
            // Unify execution projection with snapshot/rebind projection (historyLimit, includeFiles, checkpoint & trial context)
            val snapPlan = sendSnapshotManager.buildPlanForSnapshot(
                snapForExec,
                branchLeafOverride = targetBranchLeaf,
                budgetPoolKeyOverride = "task:scheduled:${task.id}",
                forceBranchLeafOverride = true,
            )
            snapPlan.copy(
                toolWhitelist = whitelist,
                preserveBrowserLeaf = true,
                fixedBranchAnchor = true,
                sendSnapshotId = snapForExec.id,
                expectedDemoMode = snapForExec.demoMode,
                budgetPoolKey = "task:scheduled:${task.id}",
            )
        } else {
            val convForPlan = initialConv.copy(currentLeafId = targetBranchLeaf)
            val mode = com.example.dalyoko.harness.AgentPermissionMode.fromStorage(task.permissionMode)
            val execModel = task.model.ifBlank { activeProfile.value.defaultModel }
            val basePlan = com.example.dalyoko.harness.planTurn(
                id = cid, conversation = convForPlan, all = allRows, attachments = allFiles,
                text = task.draftText, drafts = chosenDrafts, model = execModel,
                thinking = "auto", taskMode = mode != com.example.dalyoko.harness.AgentPermissionMode.CHAT,
                permissionMode = mode, providerProfileId = task.providerProfileId,
            )
            basePlan.copy(
                toolWhitelist = whitelist, preserveBrowserLeaf = true, fixedBranchAnchor = true,
                budgetPoolKey = "task:scheduled:${task.id}",
            ).withCheckpointAttachmentSelection(database)
        }
        val missingFiles = plan.selectedFiles.filter { a -> a.localPath.isNullOrBlank() || !java.io.File(a.localPath!!).isFile }
        if (missingFiles.isNotEmpty()) {
            throw IllegalArgumentException("附件缺失或已改变：${missingFiles.joinToString("、") { it.fileName }}（快照/检查点附件已不可用，已暂停执行且未发起模型请求）")
        }
        return plan
    }

    fun profileForIdOrNull(id: String): ProviderProfile? =
        profilesById[id] ?: if (id == DEEPSEEK_PROFILE_ID) BUILT_IN_DEEPSEEK_PROFILE else null

    /** A05: explicit user-triggered rebind of a scheduled task's send snapshot to the CURRENT environment. */
    suspend fun rebindScheduledTaskSnapshot(taskId: String): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val initialTask = database.scheduledTaskDao().get(taskId) ?: return@withContext false
        val snapId = initialTask.snapshotId ?: return@withContext false
        if (initialTask.state == com.example.dalyoko.data.local.ScheduleStates.RUNNING || initialTask.state == com.example.dalyoko.data.local.ScheduleStates.COMPLETED) return@withContext false
        val snap = database.sendSnapshotDao().get(snapId) ?: return@withContext false
        val targetLeaf = initialTask.branchLeafId
        val plan = try {
            sendSnapshotManager.buildPlanForSnapshot(snap, branchLeafOverride = targetLeaf, budgetPoolKeyOverride = "task:scheduled:$taskId", forceBranchLeafOverride = true)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            return@withContext false
        }
        val nowMs = System.currentTimeMillis()
        try {
            database.withTransaction {
                val freshTask = database.scheduledTaskDao().get(taskId) ?: return@withTransaction false
                if (freshTask.state != initialTask.state || freshTask.state == com.example.dalyoko.data.local.ScheduleStates.RUNNING || freshTask.state == com.example.dalyoko.data.local.ScheduleStates.COMPLETED) {
                    return@withTransaction false
                }
                if (freshTask.snapshotId != snapId || persistentTaskScheduler.isActive(taskId)) return@withTransaction false
                val refreshed = sendSnapshotManager.updateFromPlan(snap.id, plan, clearPreviousRun = false)
                database.scheduledTaskDao().upsert(
                    freshTask.copy(
                        state = com.example.dalyoko.data.local.ScheduleStates.PENDING_CONFIRM,
                        reason = "已按当前环境重新绑定发送快照（端点/凭据版本/演示状态/权限版本/预算已刷新），请核对差异后确认执行",
                        branchLeafId = targetLeaf,
                        updatedAt = nowMs,
                    ),
                )
                val cfgLimits = settingsStore.budgetConfigSnapshot().limits
                val lim = refreshed.budgetLimitMicros ?: cfgLimits.taskLimitMicros
                val poolKey = "task:scheduled:${taskId}"
                val updatedRows = database.budgetDao().updatePool(poolKey, lim, cfgLimits.taskMaxRequests, nowMs)
                if (updatedRows == 0) {
                    database.budgetDao().insertPoolIgnore(
                        com.example.dalyoko.data.local.BudgetPoolEntity(poolKey, lim, cfgLimits.taskMaxRequests, nowMs, nowMs),
                    )
                }
                true
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            false
        }
    }

    suspend fun deleteScheduledTaskWithFiles(taskId: String) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val task = persistentTaskScheduler.get(taskId)
        persistentTaskScheduler.deleteTask(taskId)
        if (task != null) {
            runCatching {
                val root = java.io.File(context.filesDir, "scheduled-drafts").canonicalFile
                val arr = kotlinx.serialization.json.Json.parseToJsonElement(task.attachmentRefsJson) as? kotlinx.serialization.json.JsonArray
                arr?.forEach { el ->
                    val obj = el as? kotlinx.serialization.json.JsonObject ?: return@forEach
                    val lp = (obj["localPath"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@forEach
                    val f = runCatching { java.io.File(lp).canonicalFile }.getOrNull() ?: return@forEach
                    if (f.parentFile?.parentFile == root) runCatching { f.parentFile?.deleteRecursively() }
                }
            }
        }
    }

    suspend fun deleteConversationData(conversationId: String) {
        runCatching { taskCoordinator.stop(conversationId) }
        runCatching {
            persistentTaskScheduler.getAll().filter { it.conversationId == conversationId }.forEach { task ->
                runCatching { persistentTaskScheduler.stopTask(task.id) }
            }
        }
        repository.deleteConversation(conversationId)
    }

    fun isDemoModeActive(): Boolean = demoModeActive

    val sendSnapshotManager: com.example.dalyoko.harness.SendSnapshotManager by lazy {
        com.example.dalyoko.harness.SendSnapshotManager(this)
    }

    val extensionRepository: com.example.dalyoko.extension.ExtensionRepository by lazy {
        com.example.dalyoko.extension.ExtensionRepository(
            store = com.example.dalyoko.extension.DataStoreExtensionStateStore(
                context.extensionDataStore,
            ),
            catalogLoader = { com.example.dalyoko.extension.BundledCatalog.loadFromAssets(context) },
            builtInCommandNames = com.example.dalyoko.ui.chat.SlashCommandCatalog.all.map { it.name }.toSet(),
            userSkillNamesProvider = { scope ->
                val demo = scope.environment == "demo"
                com.example.dalyoko.harness.WorkspaceSkills { resolveWorkspaceFor(demo) }.listSkills().map { it.name.lowercase() }.toSet()
            },
        )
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
                if (plan.expectedDemoMode ?: isDemoModeActive()) {
                    DemoChatModelProvider()
                } else {
                    val profile = profileForIdOrNull(plan.providerProfileId)
                        ?: throw IllegalStateException("所选服务商配置不存在，已阻止发送")
                    buildModelProvider(profile, key, plan.actualModel, plan.thinking)
                }
            },
            loadKey = { apiKeyStore.load() },
            tools = { ToolCatalog.tools },
            loadKeyForProfile = { pid -> apiKeyStore.load(pid) },
            profileProvider = { pid -> profileForIdOrNull(pid) },
        )
    }

    fun resolveWorkspaceFor(demo: Boolean, customWorkspaceRoot: String? = null): com.example.dalyoko.harness.WorkspaceFiles {
        if (!customWorkspaceRoot.isNullOrBlank()) {
            val dir = java.io.File(customWorkspaceRoot).canonicalFile
            require(dir.isDirectory && !java.nio.file.Files.isSymbolicLink(java.io.File(customWorkspaceRoot).toPath())) { "自定义工作区不可用：$customWorkspaceRoot" }
            return com.example.dalyoko.harness.WorkspaceFiles(dir)
        }
        return if (demo) com.example.dalyoko.harness.WorkspaceFiles.demoWorkspace() else com.example.dalyoko.harness.WorkspaceFiles.appWorkspace()
    }

    suspend fun enableOfflineDemoAndSeedArchive(): List<String> {
        settingsStore.setDemoMode(true)
        kotlinx.coroutines.withTimeout(5_000) { while (!isDemoModeActive()) kotlinx.coroutines.delay(20) }
        val ids = demoArchiveSeeder.seed()
        return ids.map { id -> id to (database.conversationDao().get(id)?.createdAt ?: Long.MAX_VALUE) }.sortedBy { it.second }.map { it.first }
    }
}
