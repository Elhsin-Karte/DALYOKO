package com.example.dalyoko.ui.chat

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.room.withTransaction
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.local.isConversationMarkedDeletedForDrafts
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.budget.BudgetExceededException
import com.example.dalyoko.data.budget.CostEstimatePreview
import com.example.dalyoko.extension.*
import java.math.BigDecimal
import java.math.RoundingMode
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.example.dalyoko.data.local.*
import com.example.dalyoko.harness.ConversationSegment
import com.example.dalyoko.harness.selectSegmentsForSummary
import com.example.dalyoko.harness.buildSegments
import com.example.dalyoko.harness.SegmentSummarizer
import com.example.dalyoko.harness.EditableContextEngine
import com.example.dalyoko.harness.SummarySourceItem
import com.example.dalyoko.data.local.ScheduledTaskEntity
import com.example.dalyoko.data.local.ScheduleStates
import com.example.dalyoko.data.local.SegmentSummaryEntity
import com.example.dalyoko.data.local.ContextCheckpointMetaEntity
import com.example.dalyoko.data.local.ContextReferenceKinds
import com.example.dalyoko.data.local.ContextReferenceEntity
import com.example.dalyoko.data.local.ContextPinEntity
import com.example.dalyoko.harness.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val MAX_EDITOR_SUMMARY_SEGMENTS = 16
private const val LEGACY_NEW_DRAFT_KEY = "__new_chat_draft__"

internal var afterRetryCopyHookForTest: (suspend () -> Unit)? = null
internal var afterScheduledDraftCopyHookForTest: (suspend () -> Unit)? = null
internal var afterPrepareSnapshotBeforeReviewHookForTest: (suspend () -> Unit)? = null
internal var afterInterruptSnapshotBeforeStartHookForTest: (suspend () -> Unit)? = null
internal var beforeInterruptStopHookForTest: (suspend () -> Unit)? = null
internal var afterRestoreClearBeforeMainHookForTest: (suspend () -> Unit)? = null
internal var afterRestoreSourceReadHookForTest: (suspend () -> Unit)? = null
internal var beforePersistFailedDraftHookForTest: (suspend () -> Unit)? = null
internal var afterEnqueueCopyBeforeRecheckHookForTest: (suspend (String) -> Unit)? = null

class ChatViewModel(
    private val container: AppContainer,
    private val id: String,
    private val fresh: Boolean,
    coordinatorOverride: TaskCoordinator? = null,
    private val draftStoreOverride: com.example.dalyoko.harness.PersistentDraftStore? = null,
    private val workspaceProviderOverride: (() -> WorkspaceFiles)? = null,
    private val extensionRepositoryOverride: ExtensionRepository? = null,
) : ViewModel() {
    private val draftStore get() = draftStoreOverride ?: container.persistentDraftStore
    private val draftRestoreDone = MutableStateFlow(false)
    private val draftSaveMutex = Mutex()
    private val repo = container.repository
    private val coordinator = coordinatorOverride ?: container.taskCoordinator
    private val snapshotManager get() = container.sendSnapshotManager
    private val sharing = SharingStarted.WhileSubscribed(5000)
    val conversation = repo.observeConversation(id).stateIn(viewModelScope, sharing, null)
    val all = repo.observeAllMessages(id).stateIn(viewModelScope, sharing, emptyList())
    val path = combine(conversation, all) { chat, rows ->
        reconstructPath(rows, chat?.currentLeafId).filterNot { it.status == "STREAMING" }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, sharing, emptyList())
    val approvals = repo.observeApprovals(id).stateIn(viewModelScope, sharing, emptyList())
    val attachments = repo.observeAttachments(id).stateIn(viewModelScope, sharing, emptyList())
    val task = coordinator.tasks.map { it[id] }.stateIn(viewModelScope, sharing, coordinator.tasks.value[id])
    val defaultModel = container.settingsStore.defaultModel.stateIn(viewModelScope, SharingStarted.Eagerly, "deepseek-flash")
    val demoMode: StateFlow<Boolean> = container.settingsStore.demoModeEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val permissionMode: StateFlow<AgentPermissionMode> = container.settingsStore.permissionMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, AgentPermissionMode.CHAT)
    private val _compacting = MutableStateFlow(false)
    val compacting: StateFlow<Boolean> = _compacting.asStateFlow()
    val uiMessage = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val models = MutableStateFlow<List<String>>(emptyList())
    val skills = MutableStateFlow<List<SkillMeta>>(emptyList())
    val busy = MutableStateFlow(false)
    val activeProfile: StateFlow<ProviderProfile> = container.activeProfile
    private val contextWindowTokens = container.settingsStore.contextWindowTokens.stateIn(viewModelScope, sharing, 128_000)
    private val prewarmSummaryEnabled = container.settingsStore.prewarmSummaryEnabled.stateIn(viewModelScope, sharing, false)
    private val _dismissedBannerLeaf = MutableStateFlow<String?>(null)
    val contextRatio: StateFlow<Float> = combine(path, contextWindowTokens) { p, window ->
        contextUsageRatio(p, window) ?: 0f
    }.stateIn(viewModelScope, sharing, 0f)
    val showContextBanner: StateFlow<Boolean> = combine(path, contextRatio, busy, compacting, _dismissedBannerLeaf) { p, ratio, isBusy, isCompacting, dismissed ->
        shouldShowContextBanner(ratio, isBusy, isCompacting, p.firstOrNull()?.content, p.lastOrNull()?.id, dismissed)
    }.stateIn(viewModelScope, sharing, false)
    private var prewarmJob: Job? = null
    private var prewarmInFlightKey: PrewarmCacheKey? = null
    private var prewarmDoneKey: PrewarmCacheKey? = null
    val previewScopeLimit = MutableStateFlow<Int?>(null)
    val budgetPreview = MutableStateFlow<CostEstimatePreview?>(null)
    val budgetBlock = MutableStateFlow<BudgetExceededException?>(null)
    private var prewarmedSummary: String? = null
    private var prewarmedEntry: PrewarmedSummary? = null

    private data class UncommittedSend(
        val runId: String,
        val text: String,
        val drafts: List<AttachmentEntity>,
        val snapshotId: String,
        val fromQueue: Boolean,
        val queueRowId: String,
        val queuePosition: Long,
        val queueCreatedAt: Long,
    )
    private val uncommittedSends = java.util.concurrent.ConcurrentHashMap<String, UncommittedSend>()

    private data class BudgetPreviewInputs(
        val draft: String, val path: List<MessageEntity>, val profile: ProviderProfile, val maxOut: Int, val scopeLimit: Int?,
        val stagedList: List<AttachmentEntity>, val chosenDefaultModel: String,
    )
    private data class PrewarmSignal(
        val ratio: Float,
        val enabled: Boolean,
        val running: Boolean,
        val compacting: Boolean,
        val profileId: String,
        val demoMode: Boolean = false,
    )
    private data class PrewarmCacheKey(
        val leaf: String,
        val model: String,
        val profileId: String,
        val demoMode: Boolean,
    )
    val localError = MutableStateFlow<String?>(null)
    internal val composerRevision = java.util.concurrent.atomic.AtomicLong(0L)
    private fun bumpComposerRevision() { composerRevision.incrementAndGet() }
    val draft: MutableStateFlow<String> = ComposerTrackedStateFlow(MutableStateFlow(""), ::bumpComposerRevision)
    val staged: MutableStateFlow<List<AttachmentEntity>> = ComposerTrackedStateFlow(MutableStateFlow(emptyList()), ::bumpComposerRevision)
    data class FailedEnqueueDraft(val text: String, val attachments: List<AttachmentEntity>)
    data class FailedDraftItem(val key: String, val text: String, val attachments: List<AttachmentEntity>, val updatedAt: Long, val missingCount: Int = 0)
    val failedDraft = MutableStateFlow<FailedEnqueueDraft?>(null)
    val failedDrafts = MutableStateFlow<List<FailedDraftItem>>(emptyList())
    val hasKey = MutableStateFlow(container.apiKeyStore.hasKey(activeProfile.value.id) || demoMode.value)
    val hasRealApiKey = MutableStateFlow(container.apiKeyStore.hasKey(activeProfile.value.id))
    val canSend: StateFlow<Boolean> get() = hasKey
    val taskMode = MutableStateFlow(coordinator.tasks.value[id]?.taskMode ?: false)
    val thinking = MutableStateFlow("auto")
    private val _queued = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queued: StateFlow<List<QueuedMessage>> = _queued.asStateFlow()
    private val sendMutex = Mutex()
    private val draining = AtomicBoolean(false)
    private var created = !fresh

    init {
        refreshSkills()
        viewModelScope.launch { container.settingsStore.demoModeEnabled.drop(1).collect { refreshSkills() } }
        viewModelScope.launch {
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            val previewExtra = combine(previewScopeLimit, staged, defaultModel) { s, st, m -> Triple(s, st, m) }
            combine(draft, path, activeProfile, container.settingsStore.maxOutputTokensBudget, previewExtra) { d, p, profile, maxOut, extra ->
                BudgetPreviewInputs(d, p, profile, maxOut, extra.first, extra.second, extra.third)
            }.debounce { input -> if (input.draft.isEmpty() && input.stagedList.isEmpty()) 0L else 180L }
                .collectLatest { (d, p, profile, maxOut, scopeLimit, stg, defModel) ->
                withContext(Dispatchers.IO) {
                    val fullPreview = runCatching {
                        container.recovered.await()
                        val chat = repo.getConversation(id)
                        val allRows = repo.getAllMessages(id)
                        val files = container.database.attachmentDao().getByConversation(id)
                        val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: defModel
                        val rawPlan = planTurn(
                            id, chat, allRows, files, d.ifBlank { "（上下文预览）" }, stg, model,
                            thinking.value, permissionMode.value != AgentPermissionMode.CHAT,
                            null, null, permissionMode.value, profile.id,
                        )
                        val scoped = (if (scopeLimit != null) rawPlan.copy(historyLimit = scopeLimit) else rawPlan)
                            .withCheckpointAttachmentSelection(container.database)
                            .copy(budgetPoolKey = "task:user:${rawPlan.user.id}")
                        val (msgs, specs) = buildReadOnlyRequestProjection(container, scoped)
                        container.budgetGate.previewEstimate(
                            messages = msgs, tools = specs,
                            model = scoped.actualModel,
                            providerProfileId = profile.id,
                            host = profile.baseUrl.toHttpUrlOrNull()?.host.orEmpty(),
                            providerType = profile.type.name,
                            defaultMaxTokens = maxOut, poolKey = null,
                        )
                    }.getOrNull()
                    if (fullPreview != null) {
                        budgetPreview.value = fullPreview
                    } else {
                        runCatching {
                            val rows = (if (scopeLimit != null) p.takeLast(scopeLimit) else p).filter { it.role in listOf(MessageRoles.USER, MessageRoles.ASSISTANT) }
                            val baseMsgs = rows.map { m ->
                                AgentMessage(if (m.role == MessageRoles.USER) AgentRole.USER else AgentRole.ASSISTANT, m.content)
                            } + (if (d.isBlank()) emptyList() else listOf(AgentMessage(AgentRole.USER, d)))
                            val msgs = if (baseMsgs.isEmpty()) listOf(AgentMessage(AgentRole.USER, " ")) else baseMsgs
                            val tools = if (taskMode.value) ToolCatalog.tools.map { it.spec } else emptyList()
                            budgetPreview.value = container.budgetGate.previewEstimate(
                                messages = msgs, tools = tools,
                                model = conversation.value?.modelId?.takeIf { it.isNotBlank() } ?: container.settingsStore.defaultModel.first(),
                                providerProfileId = profile.id,
                                host = profile.baseUrl.toHttpUrlOrNull()?.host.orEmpty(),
                                providerType = profile.type.name,
                                defaultMaxTokens = maxOut, poolKey = null,
                            )
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            container.budgetGate.budgetBlocks.collect { e ->
                val runId = coordinator.tasks.value[id]?.runId
                val belongsHere = e.poolKey == "conv:$id" || e.poolKey.startsWith("conv:$id:") ||
                    (runId != null && e.poolKey == "run:$runId") || withContext(Dispatchers.IO) {
                        when {
                            e.poolKey.startsWith("task:user:") -> runCatching {
                                container.database.messageDao().get(e.poolKey.removePrefix("task:user:"))?.conversationId == id
                            }.getOrDefault(false)
                            e.poolKey.startsWith("task:snap:") -> runCatching {
                                container.database.sendSnapshotDao().get(e.poolKey.removePrefix("task:snap:"))?.conversationId == id
                            }.getOrDefault(false)
                            else -> false
                        }
                    }
                if (belongsHere) budgetBlock.value = e
            }
        }
        viewModelScope.launch {
            container.budgetGate.attachmentCostWarnings.collect { msg ->
                uiMessage.emit(msg)
            }
        }
        viewModelScope.launch {
            permissionMode.collect { mode ->
                taskMode.value = mode != AgentPermissionMode.CHAT
            }
        }
        viewModelScope.launch {
            demoMode.collect { refreshKey() }
        }
        viewModelScope.launch {
            var previousProfileId: String? = null
            activeProfile.collect { profile ->
                val changed = previousProfileId != null && previousProfileId != profile.id
                previousProfileId = profile.id
                refreshKey()
                if (changed) {
                    prewarmJob?.cancel()
                    prewarmInFlightKey = null
                    prewarmDoneKey = null
                    prewarmedSummary = null
                    prewarmedEntry = null
                    withContext(Dispatchers.IO) {
                        repo.updateConversationModel(id, profile.defaultModel)
                        snapshotManager.pauseQueuedForConversation(id, "活动服务商已切换，队列已暂停")
                    }
                }
            }
        }
        viewModelScope.launch {
            combine(contextRatio, prewarmSummaryEnabled, busy, compacting, activeProfile) { ratio, enabled, isBusy, isCompacting, profile ->
                PrewarmSignal(ratio, enabled, isBusy || isCompacting || coordinator.busy(id), isCompacting, profile.id)
            }.combine(demoMode) { signal, dm -> signal.copy(demoMode = dm) }.combine(path) { signal, branchPath -> signal to branchPath }.collect { (signal, branchPath) ->
                maybeStartPrewarm(signal, branchPath)
            }
        }
        viewModelScope.launch {
            demoMode.drop(1).collect {
                prewarmJob?.cancel()
                prewarmInFlightKey = null
                prewarmedSummary = null
                prewarmedEntry = null
                prewarmDoneKey = null
            }
        }
        viewModelScope.launch {
            coordinator.tasks.map { it[id] }.collect { state ->
                if (state?.saved == true) created = true
            }
        }
        viewModelScope.launch {
            var wasRunning = false
            coordinator.tasks.map { it[id] }.collect { st ->
                val isRunning = st?.running == true
                if (wasRunning && !isRunning) {
                    if (st?.outcome == RunStatuses.COMPLETED) {
                        triggerDrain()
                    } else {
                        snapshotManager.pauseQueuedForConversation(id, "前一轮未自然完成（${st?.outcome ?: "中断"}），队列已暂停")
                    }
                }
                wasRunning = isRunning
            }
        }
        viewModelScope.launch {
            coordinator.tasks.map { it[id] }.collect { st ->
                if (st != null && !st.running && st.outcome != null) maybeRecoverUncommitted(st)
            }
        }
        viewModelScope.launch {
            container.database.sendSnapshotDao().observeQueuedSnapshots(id).collect { rows ->
                _queued.value = rows.map { snap ->
                    QueuedMessage(
                        id = snap.id,
                        text = snap.draftText,
                        attachments = decodeAttachmentStamps(snap.attachmentManifestJson).map { it.toDraftAttachment(id) },
                        taskMode = snap.taskMode,
                        model = snap.model,
                        thinking = snap.thinking,
                        createdAt = snap.createdAt,
                        status = snap.status,
                        pauseReason = snap.pauseReason,
                        providerLabel = snap.providerLabel,
                    )
                }
            }
        }
        val revBeforeDraftLoad = composerRevision.get()
        viewModelScope.launch {
            try {
                val keyToLoad = currentDraftKey
                val loaded = withContext(Dispatchers.IO) {
                    runCatching {
                        draftStore.load(keyToLoad)?.let { row ->
                            row.text to com.example.dalyoko.harness.PersistentDraftStore.deserializeStagedDetailed(row.stagedJson)
                        }
                    }.getOrNull()
                }
                val resolved = loaded ?: if (fresh) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            draftStore.load(LEGACY_NEW_DRAFT_KEY)?.let { legacyRow ->
                                val det = com.example.dalyoko.harness.PersistentDraftStore.deserializeStagedDetailed(legacyRow.stagedJson)
                                draftStore.save(keyToLoad, legacyRow.text, det.available, null)
                                draftStore.clear(LEGACY_NEW_DRAFT_KEY)
                                legacyRow.text to det
                            }
                        }.getOrNull()
                    }
                } else null
                if (resolved != null) {
                    if (composerRevision.get() == revBeforeDraftLoad) {
                        if (draft.value.isBlank() && resolved.first.isNotBlank()) draft.value = resolved.first
                        val stagedRestore = resolved.second
                        if (staged.value.isEmpty() && stagedRestore.available.isNotEmpty()) staged.value = stagedRestore.available
                        if (stagedRestore.corrupt || stagedRestore.missingNames.isNotEmpty()) {
                            val totalStaged = stagedRestore.available.size + stagedRestore.missingNames.size
                            localError.value = if (stagedRestore.corrupt) {
                                "暂存草稿附件清单数据损坏，原附件未能完整恢复，请重新添加后再发送（草稿文本已恢复）。"
                            } else {
                                "草稿附件已恢复 ${stagedRestore.available.size}/${totalStaged} 个，${stagedRestore.missingNames.size} 个无法读取（${stagedRestore.missingNames.take(4).joinToString("、") { it.take(40) }}），请重新添加或确认移除后再发送。"
                            }
                        }
                    } else {
                        // User edited composer during async load: never mix partial text/attachments; keep loaded draft recoverable
                        container.appScope.launch(Dispatchers.IO) {
                            runCatching {
                                persistFailedDraftRecordInDb(resolved.first, resolved.second.available)
                                refreshFailedDraftsNow()
                            }
                        }
                        localError.value = "暂存草稿加载完成时检测到输入框已被修改，未自动覆盖或混搭当前输入；原草稿已单独保存在未入队草稿列表中供手动恢复或重试。"
                    }
                }
            } finally {
                draftRestoreDone.value = true
            }
        }
        viewModelScope.launch(Dispatchers.IO) { refreshFailedDraftsNow() }
        viewModelScope.launch {
            draftRestoreDone.first { it }
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            combine(draft, staged) { d, st -> d to st }.debounce(250).collect { (d, st) ->
                if (deleted || isConversationMarkedDeletedForDrafts(id)) return@collect
                draftSaveMutex.withLock {
                    if (deleted || isConversationMarkedDeletedForDrafts(id)) return@withLock
                    val key = currentDraftKey
                    withContext(Dispatchers.IO) {
                        if (!deleted && !isConversationMarkedDeletedForDrafts(id)) {
                            runCatching { draftStore.save(key, d, st, null) }
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            coordinator.tasks.map { it[id] }.collect { st ->
                if (st != null && st.saved) migrateDraftKeyIfNeeded()
            }
        }
    }
    @Volatile
    private var currentDraftKey: String = if (fresh) "new:$id" else id

    @Volatile
    private var deleted = false

    private suspend fun migrateDraftKeyIfNeeded() {
        if (deleted) return
        draftSaveMutex.withLock {
            val oldKey = currentDraftKey
            if (oldKey == id) return@withLock
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching {
                    draftStore.save(id, draft.value, staged.value, null)
                    draftStore.clear(oldKey)
                    currentDraftKey = id
                }
            }
        }
    }

    fun flushDraftToDisk() {
        if (deleted) return
        container.appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            draftSaveMutex.withLock {
                if (deleted) return@withLock
                val key = currentDraftKey
                val d = draft.value
                val st = staged.value
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    if (!deleted && !isConversationMarkedDeletedForDrafts(id)) {
                        runCatching { draftStore.save(key, d, st, null) }
                    }
                }
            }
        }
    }

    fun refreshKey() {
        val real = container.apiKeyStore.hasKey(activeProfile.value.id)
        hasRealApiKey.value = real
        hasKey.value = real || demoMode.value
    }

    suspend fun isLastErrorRetryCostUncertain(): Boolean = withContext(Dispatchers.IO) {
        val run = container.database.agentRunDao().getLatestFailedForConversation(id) ?: return@withContext false
        val entries = container.database.budgetDao().getByRun(run.id)
        entries.any { it.settlementState == "RESERVED" || it.settlementState == "PENDING_REVIEW" }
    }

    internal suspend fun buildCurrentRequestProjectionForMemory(): List<AgentMessage> = withContext(Dispatchers.IO) {
        val allRows = repo.getAllMessages(id)
        val chat = repo.getConversation(id)
        val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: defaultModel.value
        val text = draft.value.ifBlank { "（本次预览提问占位）" }
        val plan = planTurn(
            id, chat, allRows, container.database.attachmentDao().getByConversation(id),
            text, emptyList(), model, thinking.value, false,
            providerProfileId = activeProfile.value.id,
        ).withCheckpointAttachmentSelection(container.database)
        buildReadOnlyRequestProjection(container, plan).first
    }
    fun dismissContextBanner() { _dismissedBannerLeaf.value = path.value.lastOrNull()?.id }

    private fun maybeStartPrewarm(signal: PrewarmSignal, branchPath: List<MessageEntity>) {
        if (!shouldPrewarmSummary(signal.ratio, signal.enabled, signal.running, signal.compacting, branchPath.size)) {
            if (!signal.enabled) {
                prewarmJob?.cancel()
                prewarmInFlightKey = null
            }
            return
        }
        val expectedLeaf = conversation.value?.currentLeafId ?: branchPath.lastOrNull()?.id ?: return
        val model = conversation.value?.modelId?.takeIf { it.isNotBlank() } ?: defaultModel.value
        val key = PrewarmCacheKey(expectedLeaf, model, signal.profileId, signal.demoMode)
        val fullChunks = ContextCompactor.buildFullCoverageChunks(branchPath)
        if (fullChunks.size > 1) {
            // Never auto-prewarm multi-chunk conversations (no dozens of background paid calls), and never cache a truncated summary.
            if (prewarmInFlightKey != null) {
                prewarmJob?.cancel()
                prewarmInFlightKey = null
            }
            prewarmedSummary = null
            prewarmedEntry = null
            prewarmDoneKey = null
            return
        }
        if (prewarmDoneKey == key && prewarmedSummary != null) return
        if (prewarmJob?.isActive == true && prewarmInFlightKey == key) return
        prewarmJob?.cancel()
        prewarmInFlightKey = key
        prewarmJob = viewModelScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    withTimeout(120_000L) {
                        coordinator.completeOnce(
                            systemPrompt = ContextCompactor.SYSTEM_PROMPT,
                            userPrompt = ContextCompactor.buildUserPrompt(fullChunks.first()),
                            model = model,
                            thinking = "off",
                            providerProfileId = signal.profileId,
                            budgetKind = com.example.dalyoko.data.budget.AttemptKinds.PREWARM,
                            budgetPoolKey = taskSharedSummaryPoolKey(),
                            budgetConversationId = id,
                            expectedDemoMode = signal.demoMode,
                        )
                    }
                }
                val currentLeaf = withContext(Dispatchers.IO) { repo.getConversation(id)?.currentLeafId }
                if (currentLeaf == expectedLeaf && summary.isNotBlank() && signal.demoMode == container.isDemoModeActive()) {
                    val entry = PrewarmedSummary(
                        text = summary,
                        coveredMessageIds = branchPath.map { it.id },
                        sourceHash = transcriptSourceHash(branchPath),
                        strategyVersion = CURRENT_SUMMARY_POLICY_VERSION,
                        completeCoverage = fullChunks.size == 1,
                    )
                    prewarmedEntry = entry
                    prewarmedSummary = summary
                    prewarmDoneKey = key
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Background prewarm is opportunistic; failures stay silent until manual compact.
            } finally {
                if (prewarmInFlightKey == key) prewarmInFlightKey = null
            }
        }
    }
    private fun skillWorkspace(demo: Boolean): WorkspaceFiles =
        workspaceProviderOverride?.invoke() ?: container.resolveWorkspaceFor(demo)

    fun refreshSkills() {
        viewModelScope.launch {
            val demo = container.settingsStore.demoModeEnabled.first()
            skills.value = withContext(Dispatchers.IO) {
                runCatching { WorkspaceSkills { skillWorkspace(demo) }.listSkills() }.getOrDefault(emptyList())
            }
        }
    }
    fun runSkillCommand(name: String, args: String = "") {
        if (busy.value || coordinator.busy(id)) return
        viewModelScope.launch {
            try {
                val body = withContext(Dispatchers.IO) {
                    val demo = container.settingsStore.demoModeEnabled.first()
                    WorkspaceSkills { skillWorkspace(demo) }.loadSkillBody(name)
                }
                draft.value = SlashCommandCatalog.expandSkillUserPrompt(name, body, args)
                prepare()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                localError.value = e.message?.take(280) ?: "加载技能失败"
            }
        }
    }
    fun clearError() { localError.value = null; coordinator.clearError(id) }

    suspend fun retryLastErrorSuspend(): Boolean {
        container.recovered.await()
        val target: MessageEntity? = withContext(Dispatchers.IO) {
            val failedRun = container.database.agentRunDao().getLatestFailedForConversation(id)
            failedRun?.let { run -> container.database.messageDao().get(run.userMessageId)?.takeIf { it.role == MessageRoles.USER } }
        } ?: path.value.lastOrNull { it.role == MessageRoles.USER }
        val msg = target ?: return false
        if (coordinator.busy(id)) return false
        val plan = withContext(Dispatchers.IO) {
            val chat = repo.getConversation(id)
            require(!created || chat != null) { "会话已删除" }
            val allRows = repo.getAllMessages(id)
            val files = container.database.attachmentDao().getByConversation(id)
            val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: container.settingsStore.defaultModel.first()
            val mode = permissionMode.value
            planTurn(id, chat, allRows, files, msg.content, emptyList(), model, thinking.value, mode != AgentPermissionMode.CHAT, null, msg.id, mode, activeProfile.value.id)
                .withCheckpointAttachmentSelection(container.database)
                .withTrialOriginContext(container.database)
                .copy(expectedDemoMode = container.settingsStore.demoModeEnabled.first())
        }
        busy.value = true
        return try {
            val runId = withContext(Dispatchers.IO) { coordinator.startWithRunId(plan) } ?: return false
            coordinator.awaitRun(runId, 25_000L)
        } finally {
            busy.value = false
        }
    }
    fun stop() = coordinator.stop(id)
    private fun operate(block: suspend () -> Unit) {
        if (busy.value || coordinator.busy(id)) return
        busy.value = true
        clearError()
        viewModelScope.launch {
            try { block() } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { localError.value = e.message?.take(280) ?: "操作失败" }
            finally { busy.value = false }
        }
    }
    fun pick(uris: List<Uri>) = operate {
        require(uris.size + staged.value.size <= 8) { "一次最多添加 8 个附件" }
        for (uri in uris) {
            val file = withContext(Dispatchers.IO) { stageAttachment(container.context, uri) }
            staged.update { it + file }
        }
    }
    fun remove(file: AttachmentEntity) {
        if (coordinator.busy(id) || file !in staged.value) return
        staged.update { it - file }
        viewModelScope.launch(Dispatchers.IO) { file.localPath?.let { File(it).delete() } }
    }
    val pendingReview = MutableStateFlow<PendingSendReview?>(null)

    private suspend fun computeHighRiskReviewReasons(
        plan: TurnPlan,
        isRetry: Boolean,
        estimatedHighCnyMicros: Long?,
        recoveredSource: String?,
    ): List<String> {
        val prevUserProvider = plan.path.dropLast(1).lastOrNull { it.role == MessageRoles.USER }?.provider
        val pathIds = plan.path.mapTo(HashSet()) { it.id }
        val crossRefCount = withContext(Dispatchers.IO) {
            container.database.contextReferenceDao().getByKind(id, ContextReferenceKinds.MESSAGE)
        }.count { it.targetId !in pathIds }
        val strictMode = container.settingsStore.budgetConfigSnapshot().limits.strictMode
        return highRiskReviewReasons(
            SendReviewInput(
                attachmentCount = plan.selectedFiles.size,
                contextCharCount = plan.charCount,
                providerChanged = prevUserProvider != null && prevUserProvider != plan.providerProfileId,
                autoEditPermission = plan.permissionMode == AgentPermissionMode.AUTO_EDIT && plan.taskMode,
                crossBranchReferenceCount = crossRefCount,
                estimatedHighCostCnyMicros = estimatedHighCnyMicros,
                strictModeUnboundedEstimate = strictMode && plan.selectedFiles.isNotEmpty(),
                recoveredSource = recoveredSource ?: if (isRetry) "历史提问重试" else null,
            ),
        )
    }

    fun prepare(
        edit: MessageEntity? = null,
        edited: String = "",
        retry: MessageEntity? = null,
        historyLimit: Int? = null,
        reviewConfirmed: Boolean = false,
        recoveredSource: String? = null,
    ) {
        if (edit == null && retry == null && isReservedMarketInput(draft.value)) {
            runExtensionSlashText(draft.value)
            return
        }
        operate {
        require(!compacting.value) { "正在压缩上下文，请稍候" }
        val demo = demoMode.value || container.settingsStore.demoModeEnabled.first()
        hasKey.value = container.apiKeyStore.hasKey(activeProfile.value.id) || demo
        require(hasKey.value) { "请先到设置中为当前服务商保存 API key" }
        val content = if (edit == null) draft.value else edited
        val drafts = if (edit == null && retry == null) staged.value else emptyList()
        val submitRev = composerRevision.get()
        val plan = withContext(Dispatchers.IO) {
            container.recovered.await()
            val chat = repo.getConversation(id)
            require(!created || chat != null) { "会话已删除" }
            val allRows = repo.getAllMessages(id)
            val files = container.database.attachmentDao().getByConversation(id)
            val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: container.settingsStore.defaultModel.first()
            planTurn(id, chat, allRows, files, content,
                drafts, model,
                thinking.value, permissionMode.value != AgentPermissionMode.CHAT,
                edit?.id, retry?.id, permissionMode.value,
                providerProfileId = activeProfile.value.id)
                .withCheckpointAttachmentSelection(container.database)
                .withTrialOriginContext(container.database)
        }
        val scopeLimit = historyLimit ?: (if (edit == null && retry == null) previewScopeLimit.value else null)
        val finalPlan = (if (scopeLimit != null) plan.copy(historyLimit = scopeLimit) else plan)
            .copy(budgetPoolKey = "task:user:${plan.user.id}")
        val snap = withContext(Dispatchers.IO) { snapshotManager.createFromPlan(finalPlan) }
        if (finalPlan.tooLarge) {
            withContext(Dispatchers.IO) { snapshotManager.markPaused(snap.id, "内容超出单次请求预算") }
            localError.value = "内容超出本机单次请求预算，请缩短历史范围或取消附件。"
            return@operate
        }
        if (!reviewConfirmed) {
            val snapRow = withContext(Dispatchers.IO) { container.database.sendSnapshotDao().get(snap.id) }
            val reasons = computeHighRiskReviewReasons(finalPlan, retry != null, snapRow?.estimatedCostMicros, recoveredSource)
            if (reasons.isNotEmpty()) {
                afterPrepareSnapshotBeforeReviewHookForTest?.invoke()
                val profile = container.profileForIdOrNull(finalPlan.providerProfileId)
                pendingReview.value = PendingSendReview(
                    snapshotId = snap.id,
                    plan = finalPlan,
                    reasons = reasons,
                    providerLabel = snapRow?.providerLabel ?: profile?.label ?: finalPlan.providerProfileId,
                    endpointHost = snapRow?.endpointHost ?: "",
                    budgetLimitCnyMicros = snapRow?.budgetLimitMicros,
                    estimatedHighCnyMicros = snapRow?.estimatedCostMicros,
                    demoMode = snapRow?.demoMode ?: demo,
                    clearDraftAfterSend = edit == null && retry == null,
                    draftTextSnapshot = content,
                    stagedSnapshot = drafts,
                    submitRevision = submitRev,
                )
                return@operate
            }
        }
        val started = admitAndStart(snap.id, finalPlan.copy(sendSnapshotId = snap.id), fromQueue = false)
        if (started && edit == null && retry == null) {
            if (composerRevision.get() == submitRev) {
                draft.value = ""
                staged.value = emptyList()
            }
        }
        }
    }

    fun confirmPendingReview() {
        val review = pendingReview.value ?: return
        pendingReview.value = null
        if (review.stopRunningTaskBeforeStart) {
            val expectedRev = review.submitRevision ?: composerRevision.get()
            viewModelScope.launch {
                executeInterruptDraftInternal(
                    text = review.draftTextSnapshot,
                    files = review.stagedSnapshot,
                    expectedRev = expectedRev,
                    reviewConfirmed = true,
                    frozenPlan = review.plan,
                    frozenSnapshotId = review.snapshotId,
                    expectedRunId = review.expectedRunIdToInterrupt,
                )
            }
            return
        }
        operate {
            val started = admitAndStart(review.snapshotId, review.plan.copy(sendSnapshotId = review.snapshotId), fromQueue = false)
            if (started && review.clearDraftAfterSend) {
                val revMatches = if (review.submitRevision != null) {
                    composerRevision.get() == review.submitRevision
                } else {
                    draft.value == review.draftTextSnapshot && staged.value == review.stagedSnapshot
                }
                if (revMatches) {
                    draft.value = ""
                    staged.value = emptyList()
                }
            }
        }
    }

    fun cancelPendingReview() {
        pendingExtensionPrompt.value = null
        val review = pendingReview.value ?: return
        pendingReview.value = null
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.database.sendSnapshotDao().delete(review.snapshotId) }
        }
    }

    // --- Bundled Extension Center (pure-text prompt templates) ---

    private val extensionRepo: ExtensionRepository
        get() = extensionRepositoryOverride ?: container.extensionRepository

    private fun extensionWorkspaceKey(demo: Boolean): String = runCatching {
        (workspaceProviderOverride?.invoke() ?: container.resolveWorkspaceFor(demo)).root.canonicalPath
    }.getOrElse { "workspace-$demo" }

    private val extensionScopeFlow: Flow<ExtensionScope> = container.settingsStore.demoModeEnabled
        .map { demo -> ExtensionScope.of(demo, extensionWorkspaceKey(demo)) }
        .distinctUntilChanged()

    val extensionStates: StateFlow<Map<String, ExtensionStateSnapshot>> =
        extensionRepo.observeStates(extensionScopeFlow)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val enabledExtensionItems: StateFlow<List<ExtensionItem>> =
        combine(extensionStates, skills) { states, userSkills ->
            val skillNamesLow = userSkills.mapTo(hashSetOf()) { it.name.lowercase() }
            val builtinLow = SlashCommandCatalog.all.mapTo(hashSetOf()) { it.name.lowercase() }
            val seen = HashSet<String>()
            extensionRepo.items.filter { item ->
                val st = states[item.id]
                val cmdLow = item.command.lowercase()
                st?.enabledEffective == true && item.hostSupported &&
                    cmdLow !in skillNamesLow && cmdLow !in builtinLow && seen.add(cmdLow)
            }
        }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val extensionCatalogItems: List<ExtensionItem> get() = extensionRepo.items
    val extensionCatalogError: String? get() = extensionRepo.catalogError
    val pendingExtensionPrompt = MutableStateFlow<PreparedPrompt?>(null)
    private val extensionConfirming = AtomicBoolean(false)

    private data class ExtensionPlanDraft(
        val plan: TurnPlan?,
        val crossRefCount: Int,
        val error: String?,
    )

    private suspend fun currentExtensionScopeNow(): ExtensionScope {
        val demo = container.settingsStore.demoModeEnabled.first()
        return ExtensionScope.of(demo, extensionWorkspaceKey(demo))
    }

    private fun launchExtensionTask(block: suspend () -> Unit) {
        if (busy.value || coordinator.busy(id)) {
            localError.value = "当前会话正在运行或准备中，扩展预览未启动，原输入已保留。"
            return
        }
        busy.value = true
        clearError()
        viewModelScope.launch {
            try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                localError.value = e.message?.take(280) ?: "扩展预览失败（原输入已保留）"
            } finally {
                busy.value = false
            }
        }
    }

    fun runExtensionCommand(extensionId: String, args: String = "") {
        if (busy.value || coordinator.busy(id)) {
            localError.value = "当前会话正在运行，市场模板本轮不支持排队、插话或打断，原输入已保留。"
            return
        }
        launchExtensionTask { previewExtensionInternal(extensionId, args) }
    }

    fun runExtensionSlashText(rawInput: String) {
        val head = parseMarketCommandHead(rawInput)
        if (head == null || !head.first.startsWith("dk-")) {
            localError.value = "无效的扩展命令格式，已保留原输入，未作为普通消息发送。"
            return
        }
        if (busy.value || coordinator.busy(id)) {
            localError.value = "当前会话正在运行，市场模板本轮不支持排队、插话或打断，原输入已保留。"
            return
        }
        launchExtensionTask {
            val scope = currentExtensionScopeNow()
            val enabled = extensionRepo.enabledItems(scope)
            val match = enabled.firstOrNull { it.command.lowercase() == head.first }
            if (match != null) {
                previewExtensionInternal(match.id, head.second)
            } else {
                val allStates = extensionRepo.snapshotFor(scope).values
                val candidate = allStates.firstOrNull { it.item.command.equals(head.first, ignoreCase = true) }
                val reason = when {
                    candidate == null -> "扩展命令 /${head.first} 不存在（可能拼写有误或目录已变更）"
                    !candidate.isAdded -> "扩展 /${candidate.item.command} 尚未添加"
                    !candidate.enabledEffective -> (candidate.reason ?: "扩展 /${candidate.item.command} 未启用、需复核或存在命令冲突")
                    else -> "扩展 /${candidate.item.command} 当前不可用"
                }
                localError.value = "$reason。已保留在输入框，未作为普通消息发送或排队。"
            }
        }
    }

    private suspend fun previewExtensionInternal(extensionId: String, args: String) {
        val scope = currentExtensionScopeNow()
        val demoNow = scope.environment == "demo"
        val state = extensionRepo.snapshotFor(scope)[extensionId] ?: run {
            localError.value = "扩展不存在（目录不可用或已移除），原输入已保留。"
            return
        }
        if (!state.enabledEffective) {
            localError.value = (state.reason ?: "该扩展当前未启用或需复核，不可运行") + "。已保留原输入，未发送任何请求。"
            return
        }
        if (extensionRepo.enabledItems(scope).none { it.id == extensionId }) {
            localError.value = "扩展 /${state.item.command} 与当前工作区技能或其他已启用扩展存在命令重名，已保留原命令与草稿。"
            return
        }
        val item = state.item
        if (!demoNow && !container.apiKeyStore.hasKey(activeProfile.value.id)) {
            localError.value = "请先到设置中为当前服务商保存 API key（原输入已保留，未发起任何模型请求）"
            return
        }
        val planDraft = withContext(Dispatchers.IO) {
            container.recovered.await()
            val chat = repo.getConversation(id)
            if (created && chat == null) {
                return@withContext ExtensionPlanDraft(null, 0, "会话已删除")
            }
            if (container.database.trialBranchDao().getByTrialConversationId(id) != null) {
                return@withContext ExtensionPlanDraft(null, 0, "试做会话不支持市场扩展模板（首版仅限普通空闲纯文字聊天）")
            }
            val allRows = repo.getAllMessages(id)
            val pathIds = reconstructPath(allRows, chat?.currentLeafId).mapTo(hashSetOf()) { it.id }
            val crossRefs = container.database.contextReferenceDao().getByKind(id, ContextReferenceKinds.MESSAGE)
                .count { it.targetId !in pathIds }
            val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: container.settingsStore.defaultModel.first()
            val expanded = renderExtensionPrompt(item, args)
            val rawPlan = planTurn(
                id, chat, allRows, emptyList(), expanded, emptyList(),
                model, thinking.value, false, null, null, AgentPermissionMode.CHAT, activeProfile.value.id,
            )
            ExtensionPlanDraft(toExtensionTurnPlan(rawPlan), crossRefs, null)
        }
        val plan = planDraft.plan ?: run {
            localError.value = (planDraft.error ?: "无法生成扩展预览") + "（已保留原输入，未发送）"
            return
        }
        if (plan.tooLarge) {
            localError.value = "展开后的内容超出单次请求长度上限，请缩短补充要求或历史范围（原输入已保留）"
            return
        }
        val snap = withContext(Dispatchers.IO) { snapshotManager.createFromPlan(plan, ensureBudgetPool = false) }
        val budgetBundle = computeExtensionBudgetBundle(plan, snap.endpointHost)
        val budgetCheck = budgetBundle.check
        val blockReasons = mutableListOf<String>()
        if (staged.value.isNotEmpty()) blockReasons += "输入框当前有 ${staged.value.size} 个附件，首版模板不支持附件（附件与原输入已保留）"
        if (planDraft.crossRefCount > 0) blockReasons += "当前会话包含 ${planDraft.crossRefCount} 处跨分支引用，首版模板不支持跨分支引用（引用与草稿已保留）"
        if (queued.value.any { it.status == "QUEUED" }) blockReasons += "当前会话存在排队消息，首版模板不支持在排队状态下发送"
        if (!budgetCheck.allowed) blockReasons += (budgetCheck.reason ?: "当前预算不足")

        val prepared = PreparedPrompt(
            extensionId = item.id,
            command = item.command,
            version = item.version,
            bodySha256 = item.bodySha256,
            minHostApi = item.minHostApi,
            environment = scope.environment,
            demoMode = demoNow,
            workspaceKey = scope.workspaceKey,
            conversationId = id,
            branchLeafId = plan.expectedLeaf,
            providerProfileId = plan.providerProfileId,
            model = plan.actualModel,
            originalDraft = draft.value,
            args = args,
            expandedText = renderExtensionPrompt(item, args),
            originalDraftWasMarketCommand = isReservedMarketInput(draft.value),
            createdAtMs = System.currentTimeMillis(),
        )
        val reasons = mutableListOf(
            "用户选用的模板：${item.title}（v${item.version}，命令 /${item.command}）",
            "来源：${item.author} · 扩展中心内置纯文本模板（不含脚本，不写入工作区技能目录）",
            "模板本身免费，发送后可能产生模型费用；提交的模板会成为本轮聊天记录（后续可能随历史上下文再次发送）",
            "本轮权限已封顶为纯对话 CHAT（taskMode=false，工具白名单为空，权限上限 CHAT），全局权限设置不变",
        )
        for (br in blockReasons) reasons += "【当前暂不可确认】$br"
        pendingExtensionPrompt.value = prepared
        pendingReview.value = PendingSendReview(
            snapshotId = snap.id,
            plan = plan,
            reasons = reasons,
            providerLabel = snap.providerLabel,
            endpointHost = snap.endpointHost,
            budgetLimitCnyMicros = snap.budgetLimitMicros,
            estimatedHighCnyMicros = budgetBundle.preview?.highCnyMicros ?: snap.estimatedCostMicros,
            demoMode = demoNow,
            clearDraftAfterSend = prepared.originalDraftWasMarketCommand,
            draftTextSnapshot = prepared.originalDraft,
            stagedSnapshot = staged.value,
        )
    }

    private data class ExtensionBudgetBundle(
        val check: ExtensionBudgetCheck,
        val preview: CostEstimatePreview?,
        val projectedMessagesCount: Int,
        val projectedToolCount: Int,
    )

    private suspend fun computeExtensionBudgetBundle(plan: TurnPlan, endpointHost: String): ExtensionBudgetBundle {
        val cfg = container.settingsStore.budgetConfigSnapshot()
        val profile = container.profileForIdOrNull(plan.providerProfileId)
        val providerType = profile?.type?.name ?: "DEEPSEEK"
        val proj = withContext(Dispatchers.IO) { buildReadOnlyRequestProjection(container, plan) }
        val msgs = proj.first
        val specs = proj.second
        val prev = withContext(Dispatchers.IO) {
            container.budgetGate.previewEstimate(
                messages = msgs, tools = specs, model = plan.actualModel,
                providerProfileId = plan.providerProfileId, host = endpointHost, providerType = providerType,
                defaultMaxTokens = cfg.limits.maxOutputTokens, poolKey = plan.budgetPoolKey,
            )
        }
        val poolSummary = withContext(Dispatchers.IO) {
            container.budgetGate.getPoolSummary(
                plan.budgetPoolKey ?: "task:user:${plan.user.id}",
                defaultLimitMicros = cfg.limits.taskLimitMicros,
                defaultMaxRequests = cfg.limits.taskMaxRequests,
            )
        }
        val inputUpper = prev.rule?.let { rule ->
            com.example.dalyoko.data.budget.PriceCalculator.inputUpperCnyMicros(rule, prev.estimate.upperInputTokens)
        }
        val check = evaluateExtensionBudget(
            inputUpperCnyMicros = inputUpper,
            ruleFound = prev.rule != null,
            poolRemainingMicros = poolSummary.remainingMicros,
            dailyRemainingMicros = prev.remainingDailyMicros,
            poolRequestCount = poolSummary.requestCount,
            poolMaxRequests = poolSummary.maxRequests,
            strictMode = cfg.limits.strictMode,
        )
        return ExtensionBudgetBundle(check, prev, msgs.size, specs.size)
    }

    fun confirmPendingExtensionReview() {
        val prepared = pendingExtensionPrompt.value ?: return
        val review = pendingReview.value ?: return
        if (!extensionConfirming.compareAndSet(false, true)) return
        pendingExtensionPrompt.value = null
        pendingReview.value = null
        viewModelScope.launch {
            suspend fun discardUnsentSnapshot() {
                runCatching { withContext(Dispatchers.IO) { container.database.sendSnapshotDao().delete(review.snapshotId) } }
            }
            try {
                val scope = currentExtensionScopeNow()
                val st = extensionRepo.snapshotFor(scope)[prepared.extensionId]
                val enabledNow = extensionRepo.enabledItems(scope).any { it.id == prepared.extensionId }
                val chatNow = withContext(Dispatchers.IO) { repo.getConversation(id) }
                val modelNow = chatNow?.modelId?.takeIf { it.isNotBlank() } ?: container.settingsStore.defaultModel.first()
                val demoNow = scope.environment == "demo"
                val ctx = ExtensionPromptSnapshotContext(
                    extensionExists = st != null,
                    currentVersion = st?.item?.version.orEmpty(),
                    currentBodySha256 = st?.item?.bodySha256.orEmpty(),
                    currentMinHostApi = st?.item?.minHostApi ?: 0,
                    extensionEnabledEffective = st?.enabledEffective == true && enabledNow,
                    stateReason = st?.reason ?: if (st != null && !enabledNow) "扩展未通过当前环境可用性或重名检查" else null,
                    environment = scope.environment,
                    demoMode = demoNow,
                    workspaceKey = scope.workspaceKey,
                    conversationId = id,
                    branchLeafId = chatNow?.currentLeafId,
                    providerProfileId = activeProfile.value.id,
                    model = modelNow,
                    draftNow = draft.value,
                    stagedAttachmentCount = staged.value.size,
                    busyOrRunning = coordinator.busy(id),
                )
                val invalid = extensionPreviewInvalidReason(prepared, ctx)
                if (invalid != null) {
                    discardUnsentSnapshot()
                    localError.value = "$invalid（未发出任何请求，原输入已保留）"
                    return@launch
                }
                if (!demoNow && !container.apiKeyStore.hasKey(prepared.providerProfileId)) {
                    discardUnsentSnapshot()
                    localError.value = "当前服务商 API Key 已移除或未保存，已停止发送（草稿保留，未发出请求）"
                    return@launch
                }
                val extraBlock: String? = withContext(Dispatchers.IO) {
                    if (container.database.trialBranchDao().getByTrialConversationId(id) != null) "试做会话不支持市场扩展模板" else null
                } ?: run {
                    val allRows = withContext(Dispatchers.IO) { repo.getAllMessages(id) }
                    val pathIds = reconstructPath(allRows, chatNow?.currentLeafId).mapTo(hashSetOf()) { it.id }
                    val cross = withContext(Dispatchers.IO) {
                        container.database.contextReferenceDao().getByKind(id, ContextReferenceKinds.MESSAGE).count { it.targetId !in pathIds }
                    }
                    when {
                        cross > 0 -> "当前会话存在跨分支引用（$cross 处），首版模板不支持跨分支引用"
                        queued.value.any { it.status == "QUEUED" } -> "当前会话存在排队消息，首版模板不支持在排队状态下发送"
                        else -> null
                    }
                }
                if (extraBlock != null) {
                    discardUnsentSnapshot()
                    localError.value = "$extraBlock（未发出任何请求，草稿与状态已保留）"
                    return@launch
                }
                val budgetRecheck = computeExtensionBudgetBundle(review.plan, review.endpointHost).check
                if (!budgetRecheck.allowed) {
                    discardUnsentSnapshot()
                    localError.value = budgetRecheck.reason ?: "预算校验未通过，已拦截发送（未发出模型请求，草稿保留）"
                    return@launch
                }
                val started = admitAndStart(review.snapshotId, review.plan.copy(sendSnapshotId = review.snapshotId), fromQueue = false)
                if (started && prepared.originalDraftWasMarketCommand && draft.value == prepared.originalDraft) {
                    draft.value = ""
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                localError.value = (e.message ?: "扩展确认发送失败").take(280) + "（原输入已保留）"
            } finally {
                extensionConfirming.set(false)
            }
        }
    }

    fun cancelPendingExtensionReview() {
        pendingExtensionPrompt.value = null
        val review = pendingReview.value ?: return
        pendingReview.value = null
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.database.sendSnapshotDao().delete(review.snapshotId) }
        }
    }

    private suspend fun admitAndStart(snapshotId: String, plan: TurnPlan, fromQueue: Boolean): Boolean {
        val admit = withContext(Dispatchers.IO) {
            if (fromQueue) snapshotManager.updateFromPlan(snapshotId, plan, clearPreviousRun = true)
            snapshotManager.admit(snapshotId)
        }
        if (!admit.ok) {
            localError.value = admit.reason ?: "发送前快照校验未通过，已暂停"
            return false
        }
        val execPlan = withContext(Dispatchers.IO) {
            if (fromQueue) {
                snapshotManager.buildPlanForSnapshot(container.database.sendSnapshotDao().get(snapshotId)!!)
            } else plan.copy(sendSnapshotId = snapshotId)
        }
        val started = withContext(Dispatchers.IO) {
            if (coordinator.busy(id)) false else coordinator.start(execPlan)
        }
        if (!started) {
            localError.value = "本次无法发送，请检查内容长度或正在运行的任务。"
            return false
        }
        val startedRunId = coordinator.tasks.value[id]?.runId
        withContext(Dispatchers.IO) { snapshotManager.dequeueOnly(snapshotId) }
        scheduleQueueCleanup(snapshotId, execPlan, startedRunId)
        registerUncommittedRun(
            text = if (execPlan.insertUser) execPlan.user.content else "",
            drafts = if (execPlan.insertUser) execPlan.selectedFiles.filter { it.messageId == execPlan.user.id && it.localPath != null } else emptyList(),
            snapshotId = snapshotId,
            fromQueue = fromQueue,
            runIdHint = startedRunId,
        )
        return true
    }

    private suspend fun registerUncommittedRun(
        text: String,
        drafts: List<AttachmentEntity>,
        snapshotId: String,
        fromQueue: Boolean,
        runIdHint: String?,
    ) {
        val stNow = coordinator.tasks.value[id] ?: return
        val runId = runIdHint ?: stNow.runId
        val q = if (fromQueue) {
            withContext(Dispatchers.IO) {
                runCatching { container.database.queuedSendDao().getBySnapshot(snapshotId) }.getOrNull()
            }
        } else null
        uncommittedSends[runId] = UncommittedSend(
            runId = runId, text = text, drafts = drafts, snapshotId = snapshotId,
            fromQueue = fromQueue, queueRowId = q?.id ?: snapshotId,
            queuePosition = q?.position ?: System.currentTimeMillis(), queueCreatedAt = q?.createdAt ?: System.currentTimeMillis(),
        )
        val latest = coordinator.tasks.value[id]
        if (latest != null && latest.runId == runId) maybeRecoverUncommitted(latest)
    }

    private fun maybeRecoverUncommitted(st: TaskState) {
        if (st.saved) {
            val done = uncommittedSends.remove(st.runId) ?: return
            viewModelScope.launch(Dispatchers.IO) { cleanupUnreferencedDraftFiles(done.drafts) }
            return
        }
        if (st.outcome == null) return
        val pending = uncommittedSends.remove(st.runId) ?: return
        viewModelScope.launch { handleUncommittedFailure(pending, st) }
    }

    private suspend fun cleanupUnreferencedDraftFiles(candidates: List<AttachmentEntity>) {
        if (candidates.isEmpty()) return
        draftSaveMutex.withLock {
            val draftRoot = runCatching { File(container.context.cacheDir, "drafts").canonicalFile }.getOrNull() ?: return@withLock
            val candidatePaths = LinkedHashSet<String>()
            for (a in candidates) {
                val lp = a.localPath ?: continue
                val f = runCatching { File(lp).canonicalFile }.getOrNull() ?: continue
                if (f.parentFile == draftRoot) candidatePaths += f.path
            }
            if (candidatePaths.isEmpty()) return@withLock

            val referenced = HashSet<String>()
            fun addRef(raw: String?) {
                if (raw.isNullOrBlank()) return
                runCatching { referenced += File(raw).canonicalPath }
            }
            for (p in staged.value.mapNotNull { it.localPath }) addRef(p)

            val rows = runCatching { container.database.persistentDraftDao().getAll() }.getOrDefault(emptyList())
            for (row in rows) {
                val det = runCatching { com.example.dalyoko.harness.PersistentDraftStore.deserializeStagedDetailed(row.stagedJson) }.getOrNull()
                if (det != null) for (a in det.available) addRef(a.localPath)
                if (det == null || det.corrupt) {
                    for (p in candidatePaths) if (row.stagedJson.contains(File(p).name)) referenced += p
                }
            }

            runCatching {
                container.database.query(
                    "SELECT attachmentManifestJson FROM send_snapshots WHERE status IN ('QUEUED', 'PREPARED', 'ADMITTED', 'PAUSED')",
                    emptyArray<String>(),
                ).use { cur ->
                    while (cur.moveToNext()) {
                        val j = cur.getString(0).orEmpty()
                        val stamps = runCatching { com.example.dalyoko.harness.decodeAttachmentStampsOrThrow(j) }.getOrNull()
                        if (stamps != null) {
                            for (s in stamps) addRef(s.localPath)
                        } else {
                            for (p in candidatePaths) if (j.contains(File(p).name)) referenced += p
                        }
                    }
                }
            }
            for (p in candidatePaths) {
                if (p !in referenced) runCatching { File(p).delete() }
            }
        }
    }

    private suspend fun handleUncommittedFailure(pending: UncommittedSend, st: TaskState) {
        val reason = (st.error ?: "提交前校验未通过").take(140)
        if (pending.fromQueue) {
            withContext(Dispatchers.IO) {
                runCatching {
                    container.database.withTransaction {
                        val cur = container.database.sendSnapshotDao().get(pending.snapshotId)
                        if (cur != null && cur.status != SendSnapshotStatuses.CANCELLED) {
                            container.database.queuedSendDao().insert(
                                QueuedSendEntity(
                                    id = pending.queueRowId, snapshotId = pending.snapshotId, conversationId = id,
                                    position = pending.queuePosition, createdAt = pending.queueCreatedAt,
                                    updatedAt = System.currentTimeMillis(),
                                ),
                            )
                            snapshotManager.markPaused(
                                pending.snapshotId,
                                "消息未写入会话（$reason），已退回队列不会丢失；确认分支与权限后点「复核发送」",
                            )
                        }
                    }
                }
            }
        }
        var savedSeparately = false
        withContext(Dispatchers.Main) {
            if (!pending.fromQueue) {
                if (draft.value.isBlank() && staged.value.isEmpty() && !deleted) {
                    draft.value = pending.text
                    staged.value = pending.drafts
                } else {
                    savedSeparately = true
                }
            }
        }
        var persistedSeparately = false
        if (savedSeparately) {
            persistedSeparately = withContext(Dispatchers.IO) {
                val savedKey = runCatching { persistFailedDraftRecordInDb(pending.text, pending.drafts) }.getOrNull()
                val verified = savedKey != null && runCatching { draftStore.load(savedKey) != null }.getOrDefault(false)
                runCatching { refreshFailedDraftsNow() }
                verified
            }
        }
        withContext(Dispatchers.Main) {
            localError.value = if (pending.fromQueue) {
                "排队消息未能写入会话，已退回队列并暂停自动重发（原因：$reason）"
            } else if (savedSeparately && persistedSeparately) {
                "消息未能写入会话；输入框已有新内容，原草稿已单独保存到未入队列表避免混搭（原因：$reason）"
            } else if (savedSeparately) {
                "消息未能写入会话；且原草稿写入未入队列表保存失败，请立即复制保留当前草稿与附件内容（保存失败）（原因：$reason）"
            } else {
                "消息未能写入会话，已恢复草稿与附件（原因：$reason）"
            }.take(280)
        }
    }

    private suspend fun taskSharedSummaryPoolKey(): String {
        val latestUser = withContext(Dispatchers.IO) {
            runCatching { container.database.agentRunDao().getLatestForConversation(id)?.userMessageId }.getOrNull()
        }
        return if (latestUser != null) "task:user:$latestUser" else "task:leaf:${path.value.lastOrNull()?.id ?: "root"}"
    }

    val latestRun: StateFlow<AgentRunEntity?> = container.database.agentRunDao().observeLatestForConversation(id)
        .stateIn(viewModelScope, sharing, null)

    private val continuationPrompt: String
        get() = "【继续生成】请紧接上一条被截断的回答，从截断处继续写出剩余完整内容，不要重复前面已经输出的部分。"

    private suspend fun buildContinuationPlan(): TurnPlan? = withContext(Dispatchers.IO) {
        container.recovered.await()
        val chat = repo.getConversation(id)
        require(!created || chat != null) { "会话已删除" }
        val allRows = repo.getAllMessages(id)
        val files = container.database.attachmentDao().getByConversation(id)
        val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: container.settingsStore.defaultModel.first()
        val mode = permissionMode.value
        val raw = planTurn(id, chat, allRows, files, continuationPrompt, emptyList(), model, thinking.value, mode != AgentPermissionMode.CHAT, null, null, mode, activeProfile.value.id)
            .withCheckpointAttachmentSelection(container.database)
        val prevUserId = raw.path.dropLast(1).lastOrNull { it.role == MessageRoles.USER }?.id
        raw.copy(
            expectedDemoMode = container.settingsStore.demoModeEnabled.first(),
            budgetPoolKey = if (prevUserId != null) "task:user:$prevUserId" else "task:user:${raw.user.id}",
        )
    }

    suspend fun previewContinueTruncatedEstimate(): String = withContext(Dispatchers.IO) {
        runCatching {
            val plan = buildContinuationPlan() ?: return@runCatching "当前会话不可用，无法预估继续生成费用"
            val (msgs, specs) = buildReadOnlyRequestProjection(container, plan)
            val cfg = container.settingsStore.budgetConfigSnapshot()
            val prof = activeProfile.value
            val prev = container.budgetGate.previewEstimate(
                messages = msgs, tools = specs, model = plan.actualModel,
                providerProfileId = prof.id, host = prof.baseUrl.toHttpUrlOrNull()?.host.orEmpty(),
                providerType = prof.type.name, defaultMaxTokens = cfg.limits.maxOutputTokens, poolKey = plan.budgetPoolKey,
            )
            val low = prev.lowCnyMicros?.let { "¥" + com.example.dalyoko.data.budget.PriceCalculator.formatYuan(it, 4) } ?: "待定"
            val high = prev.highCnyMicros?.let { "¥" + com.example.dalyoko.data.budget.PriceCalculator.formatYuan(it, 4) } ?: "无法精确估算"
            "预计新增输入上界约 ${prev.estimate.upperInputTokens} Token；新增预估费用约 $low – $high；逻辑任务预算池参考上限 ¥" +
                com.example.dalyoko.data.budget.PriceCalculator.formatYuan(prev.taskLimitMicros, 2)
        }.getOrElse { "预估失败（${it.message?.take(60) ?: "未知原因"}），确认后仍由预算门禁在发送前强制校验" }
    }

    fun continueTruncatedConfirmed() {
        viewModelScope.launch {
            try {
                if (coordinator.busy(id)) { localError.value = "当前会话正在生成中，请稍候"; return@launch }
                val plan = buildContinuationPlan() ?: return@launch
                val snap = withContext(Dispatchers.IO) { snapshotManager.createFromPlan(plan) }
                if (plan.tooLarge) {
                    withContext(Dispatchers.IO) { snapshotManager.markPaused(snap.id, "继续生成上下文超出单次预算") }
                    localError.value = "上下文过长，请先缩小范围后再继续生成。"
                    return@launch
                }
                admitAndStart(snap.id, plan.copy(sendSnapshotId = snap.id), fromQueue = false)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                localError.value = e.message?.take(280) ?: "继续生成启动失败"
            }
        }
    }

    fun stopAndKeepBudgetResults() {
        val blocked = budgetBlock.value ?: return
        budgetBlock.value = null
        val currentRunId = coordinator.tasks.value[id]?.runId
        if (currentRunId != null) coordinator.stopIfCurrent(id, currentRunId) else coordinator.stop(id)
    }

    fun shrinkScopeForBudget() {
        budgetBlock.value = null
        previewScopeLimit.value = 20
        viewModelScope.launch { uiMessage.emit("已切换为最近 20 条，未发送消息。请检查预估后手动发送。") }
    }

    fun dismissBudgetBlock() {
        budgetBlock.value = null
    }

    fun addBudgetToBlockedPool(yuanText: String) {
        val e = budgetBlock.value ?: return
        if (e.reasonCode != "TASK_LIMIT") return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val micros = BigDecimal(yuanText.trim()).multiply(BigDecimal(1_000_000L)).setScale(0, RoundingMode.HALF_UP).longValueExact()
                require(micros > 0L) { "追加金额需大于 0" }
                val defaultLimit = if (e.poolKey.startsWith("conv:")) container.settingsStore.taskBudgetMicros.first() else e.limitMicros
                container.budgetGate.addPoolBudget(e.poolKey, micros, defaultLimitMicros = maxOf(defaultLimit, e.limitMicros).takeIf { it > 0L })
                budgetBlock.value = null
                uiMessage.emit("已追加本次预算；可直接重新发送，不会自动跨服务商续跑")
            } catch (ex: Exception) {
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                uiMessage.emit("追加预算失败：${ex.message ?: "金额格式不正确"}")
            }
        }
    }

    fun loadModels() = operate {
        if (demoMode.value) return@operate
        val profile = activeProfile.value
        val key = withContext(Dispatchers.IO) { container.apiKeyStore.load(profile.id) }
        if (activeProfile.value.id != profile.id || demoMode.value) return@operate
        if (!key.isNullOrBlank()) {
            val loaded = withContext(Dispatchers.IO) { container.listModelsFor(profile, key) }
            if (activeProfile.value.id == profile.id && !demoMode.value) {
                models.value = loaded
            }
        }
    }
    fun chooseModel(model: String) = operate {
        repo.updateConversationModel(id, model)
        container.settingsStore.setDefaultModel(model)
    }
    private val branchSwitchSeq = java.util.concurrent.atomic.AtomicLong(0L)

    private suspend fun <T> withBranchSwitchSeq(block: suspend () -> T): T {
        branchSwitchSeq.incrementAndGet()
        try {
            return block()
        } finally {
            branchSwitchSeq.incrementAndGet()
        }
    }

    private suspend fun readStableBranchLeaf(): Pair<Long, String?> {
        while (true) {
            val s1 = branchSwitchSeq.get()
            val leaf = repo.getConversation(id)?.currentLeafId
            val s2 = branchSwitchSeq.get()
            if (s1 == s2 && s1 % 2L == 0L) return s1 to leaf
            kotlinx.coroutines.yield()
        }
    }

    fun select(target: String) = operate {
        val row = repo.getMessage(target)
        require(row?.conversationId == id && row.role != MessageRoles.TOOL && row.toolCallsJson == null) { "请选择完整的问题或回答" }
        withBranchSwitchSeq { repo.updateCurrentLeaf(id, target) }
        snapshotManager.pauseQueuedForConversation(id, "已手动切换分支，队列已暂停")
    }
    fun rename(title: String) = operate { if (title.isNotBlank()) repo.updateConversationTitle(id, title.trim()) }
    fun delete(onDeleted: () -> Unit) = operate {
        deleted = true
        draft.value = ""
        staged.value = emptyList()
        container.deleteConversationData(id)
        withContext(Dispatchers.IO) { runCatching { draftStore.clear(currentDraftKey); draftStore.clear(id) } }
        onDeleted()
    }
    fun revoke() = operate { container.database.approvalDao().revokeNetwork(id) }

    private val enqueueMutex = Mutex()

    private fun isFailedDraftKeyForConversation(k: String): Boolean =
        k == "$id#failed_enqueue" || k.startsWith("$id#failed_enqueue:") ||
            k == "new:$id#failed_enqueue" || k.startsWith("new:$id#failed_enqueue:")

    private suspend fun loadFailedDraftItemsFromDb(): List<FailedDraftItem> {
        val all = runCatching { container.database.persistentDraftDao().getAll() }.getOrDefault(emptyList())
        return all.filter { isFailedDraftKeyForConversation(it.conversationId) }
            .sortedByDescending { it.updatedAt }
            .map { row ->
                val det = com.example.dalyoko.harness.PersistentDraftStore.deserializeStagedDetailed(row.stagedJson)
                val unusable = det.available.count { a -> a.localPath.isNullOrBlank() || !File(a.localPath!!).isFile }
                val missingCount = det.missingNames.size + unusable + (if (det.corrupt) 1 else 0)
                FailedDraftItem(row.conversationId, row.text, det.available, row.updatedAt, missingCount = missingCount)
            }
    }

    private suspend fun refreshFailedDraftsNow() {
        val items = loadFailedDraftItemsFromDb()
        failedDrafts.value = items
        failedDraft.value = items.firstOrNull()?.let { FailedEnqueueDraft(it.text, it.attachments) }
    }

    fun refreshFailedDrafts() {
        viewModelScope.launch(Dispatchers.IO) { runCatching { refreshFailedDraftsNow() } }
    }

    private suspend fun persistFailedDraftRecordInDb(text: String, files: List<AttachmentEntity>): String? {
        beforePersistFailedDraftHookForTest?.invoke()
        if (deleted || isConversationMarkedDeletedForDrafts(id)) return null
        if (text.isBlank() && files.isEmpty()) return null
        val key = currentDraftKey
        val candidates = ArrayList<String>()
        candidates.add("$key#failed_enqueue")
        repeat(20) { candidates.add("$key#failed_enqueue:${UUID.randomUUID()}") }
        for (candidate in candidates) {
            val inserted = runCatching {
                container.database.withTransaction {
                    if (deleted || isConversationMarkedDeletedForDrafts(id)) return@withTransaction false
                    if (draftStore.load(candidate) == null) {
                        draftStore.save(candidate, text, files, null)
                        true
                    } else false
                }
            }.getOrDefault(false)
            if (inserted) return candidate
        }
        return null
    }

    private fun findCommittedQueueSnapshotId(dirId: String): String? {
        // Exact pre-assigned snapshot PK lookup (works for pure text too), with legacy manifest fallback.
        return container.database.query(
            "SELECT id FROM send_snapshots WHERE id = ? OR (conversationId = ? AND attachmentManifestJson LIKE ?) LIMIT 1",
            arrayOf(dirId, id, "%$dirId%"),
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }

    private fun handleFailedEnqueueOutcome(
        dirId: String,
        text: String,
        files: List<AttachmentEntity>,
        submitRev: Long,
        causeMessage: String,
    ) {
        container.appScope.launch(Dispatchers.IO) {
            val committed: Boolean? = runCatching { findCommittedQueueSnapshotId(dirId) != null }.getOrNull()
            if (committed == true) {
                // Snapshot is already persisted for this queue batch: keep files, never duplicate into composer/failed list
                return@launch
            }
            if (committed == false) {
                // Confirmed no persisted snapshot references this staging dir: safe to remove temporary copy
                runCatching { deleteQueueDir(dirId) }
            }
            val savedKey = runCatching { persistFailedDraftRecordInDb(text, files) }.getOrNull()
            val refreshedItems = loadFailedDraftItemsFromDb()
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                if (savedKey != null && composerRevision.get() == submitRev && !deleted) {
                    draft.value = text
                    staged.value = files
                }
                failedDrafts.value = refreshedItems
                failedDraft.value = refreshedItems.firstOrNull()?.let { FailedEnqueueDraft(it.text, it.attachments) }
                localError.value = causeMessage.take(240)
            }
        }
    }

    fun restoreFailedDraft(key: String) {
        if (!isFailedDraftKeyForConversation(key)) return
        val revBefore = composerRevision.get()
        viewModelScope.launch(Dispatchers.IO) {
            if (deleted || isConversationMarkedDeletedForDrafts(id)) return@launch
            if (draft.value.isNotBlank() || staged.value.isNotEmpty() || composerRevision.get() != revBefore) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    localError.value = "当前输入框已有新内容，未覆盖原输入；原失败草稿完整保留，可直接点击「重试入队」或先清空输入框后再恢复"
                }
                return@launch
            }
            val row = runCatching { draftStore.load(key) }.getOrNull() ?: return@launch
            afterRestoreSourceReadHookForTest?.invoke()
            val det = com.example.dalyoko.harness.PersistentDraftStore.deserializeStagedDetailed(row.stagedJson)
            // N77-A: pure-attachment draft whose attachments are all invalid, or corrupt manifest: keep original row untouched.
            if (det.corrupt || (row.text.isBlank() && det.available.isEmpty())) {
                runCatching { refreshFailedDraftsNow() }
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    localError.value = if (det.corrupt) {
                        "原失败草稿附件清单已损坏，原记录已保留未删除，请在未入队草稿列表中核对后再处理"
                    } else {
                        "原草稿仅包含附件，但附件均已失效（缺失：${det.missingNames.take(4).joinToString("、")}），原记录与缺失文件名已保留未删"
                    }
                }
                return@launch
            }

            // N77-B/C: one NonCancellable critical section under draftSaveMutex covering target persist, source delete
            // and single-block Main composer assignment, so flushDraftToDisk()/onCleared() can never overwrite A with stale empty input.
            val outcome: String = withContext(NonCancellable) {
                draftSaveMutex.withLock {
                    withContext(Dispatchers.IO) {
                        if (deleted || isConversationMarkedDeletedForDrafts(id) ||
                            composerRevision.get() != revBefore || draft.value.isNotBlank() || staged.value.isNotEmpty()
                        ) {
                            "aborted"
                        } else {
                            val latestSource = runCatching { draftStore.load(key) }.getOrNull()
                            if (latestSource == null || latestSource != row) {
                                "sourceChanged"
                            } else {
                                val saved = runCatching {
                                    draftStore.save(currentDraftKey, row.text, det.available, null)
                                    draftStore.load(currentDraftKey) != null
                                }.getOrDefault(false)
                                if (!saved) {
                                    "saveFailed"
                                } else if (!draftStore.clearIfUnchanged(row)) {
                                    "sourceChanged"
                                } else {
                                    afterRestoreClearBeforeMainHookForTest?.invoke()
                                    val assigned = kotlinx.coroutines.withContext(Dispatchers.Main) {
                                        if (composerRevision.get() == revBefore && draft.value.isBlank() && staged.value.isEmpty()) {
                                            draft.value = row.text
                                            staged.value = det.available
                                            true
                                        } else false
                                    }
                                    if (assigned) {
                                        "ok"
                                    } else {
                                        runCatching { persistFailedDraftRecordInDb(row.text, det.available) }
                                        "mixedSafe"
                                    }
                                }
                            }
                        }
                    }
                }
            }
            withContext(NonCancellable + Dispatchers.IO) {
                if (outcome == "ok" || outcome == "mixedSafe" || outcome == "sourceChanged") runCatching { refreshFailedDraftsNow() }
            }
            kotlinx.coroutines.withContext(NonCancellable + Dispatchers.Main) {
                when (outcome) {
                    "ok" -> localError.value = if (det.missingNames.isNotEmpty()) {
                        "失败草稿正文已恢复，但有 ${det.missingNames.size} 个原附件已无法读取，请核对后再发送"
                    } else "已恢复失败草稿到输入框"
                    "mixedSafe" -> localError.value = "恢复期间输入框出现了新内容，未覆盖你的新输入；原草稿已保留在失败列表中可随时查看"
                    "saveFailed" -> localError.value = "恢复草稿写入本地持久草稿失败，失败列表中的原记录已完整保留未删"
                    "sourceChanged" -> localError.value = "恢复期间原失败草稿已被修改或替换，未删除或覆盖同键新记录；请在未入队列表核对"
                    else -> Unit
                }
            }
        }
    }

    fun restoreFailedDraftToComposer() {
        viewModelScope.launch(Dispatchers.IO) {
            val items = loadFailedDraftItemsFromDb()
            val first = items.firstOrNull() ?: return@launch
            restoreFailedDraft(first.key)
        }
    }

    fun deleteFailedDraft(key: String) {
        if (!isFailedDraftKeyForConversation(key)) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { draftStore.clear(key) }
            runCatching { refreshFailedDraftsNow() }
        }
    }

    private val retryingDraftKeys = java.util.Collections.synchronizedSet(HashSet<String>())

    fun retryFailedDraft(key: String) = retryFailedDraftInternal(key, allowMissingAttachments = false)

    fun retryFailedDraftAllowMissing(key: String) = retryFailedDraftInternal(key, allowMissingAttachments = true)

    private fun retryFailedDraftInternal(key: String, allowMissingAttachments: Boolean) {
        if (!isFailedDraftKeyForConversation(key)) return
        if (!retryingDraftKeys.add(key)) return
        viewModelScope.launch(Dispatchers.IO) {
            val dirId = UUID.randomUUID().toString()
            var txCommittedSnapshotId: String? = null
            try {
                val row = draftStore.load(key) ?: return@launch
                val det = com.example.dalyoko.harness.PersistentDraftStore.deserializeStagedDetailed(row.stagedJson)
                val unusable = det.available.filter { a -> a.localPath.isNullOrBlank() || !File(a.localPath!!).isFile }
                if (!allowMissingAttachments && (det.corrupt || det.missingNames.isNotEmpty() || unusable.isNotEmpty())) {
                    runCatching { refreshFailedDraftsNow() }
                    val missingCount = det.missingNames.size + unusable.size + (if (det.corrupt) 1 else 0)
                    val names = (det.missingNames + unusable.map { it.fileName }).distinct().take(4).joinToString("、")
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        localError.value = "原失败草稿有 $missingCount 个附件缺失或无法读取/清单损坏（$names），已暂停重试且未发送任何内容。可点「恢复草稿」核对后重选附件，或明确确认「仅发可读项」。"
                    }
                    return@launch
                }
                val filesForRetry = if (allowMissingAttachments) {
                    det.available.filter { a -> a.localPath != null && File(a.localPath!!).isFile }
                } else det.available
                if (row.text.isBlank() && filesForRetry.isEmpty()) {
                    kotlinx.coroutines.withContext(Dispatchers.Main) { localError.value = "原失败草稿正文与附件均不可读，无法重试入队（草稿仍保留）" }
                    return@launch
                }

                // Capture immutable environment ONCE, copy attachments to queue staging like normal enqueue, then re-verify env.
                val capturedProfile = activeProfile.value
                val profileId = capturedProfile.id
                val baseUrl0 = capturedProfile.baseUrl
                val mode0 = permissionMode.value
                val th0 = thinking.value
                val cred0 = container.apiKeyStore.credentialVersion(profileId)
                val policyRev0 = container.settingsStore.policySnapshot().revision
                val demo0 = container.settingsStore.demoModeEnabled.first()
                val model = conversation.value?.modelId?.takeIf { it.isNotBlank() }
                    ?: defaultModel.value.takeIf { it.isNotBlank() } ?: capturedProfile.defaultModel

                val copied = withContext(Dispatchers.IO) { copyForQueue(dirId, filesForRetry) }
                afterRetryCopyHookForTest?.invoke()
                fun normBase(u: String): String = runCatching { com.example.dalyoko.data.ProviderBaseUrlValidator.normalize(u) }.getOrElse { u }
                val profileAfter = activeProfile.value
                val envChanged = profileAfter.id != profileId ||
                    normBase(profileAfter.baseUrl) != normBase(baseUrl0) ||
                    permissionMode.value != mode0 ||
                    container.apiKeyStore.credentialVersion(profileId) != cred0 ||
                    container.settingsStore.policySnapshot().revision != policyRev0
                if (envChanged) {
                    deleteQueueDir(dirId)
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        localError.value = "重试复制附件期间模型服务商或权限环境已切换，已暂停未入队；失败草稿完整保留，请核对环境后再次重试"
                    }
                    return@launch
                }

                val leaf = repo.getConversation(id)?.currentLeafId
                val pauseReason = when {
                    allowMissingAttachments && (det.missingNames.isNotEmpty() || unusable.isNotEmpty()) ->
                        "用户明确确认仅发送剩余可读附件（原部分附件已缺失），请核对后手动发送"
                    else -> "失败草稿重试入队：已暂停自动发送，需用户在队列中确认后发送"
                }
                val snap = snapshotManager.prepareQueuedSnapshotEntity(
                    conversationId = id,
                    draftText = row.text,
                    draftAttachments = copied,
                    model = model,
                    thinking = th0,
                    permissionMode = mode0,
                    profileId = profileId,
                    previousRunId = null,
                    expectedLeaf = leaf,
                    baseUrlOverride = normBase(baseUrl0),
                    credentialVersionOverride = cred0,
                    demoModeOverride = demo0,
                    policyRevisionOverride = policyRev0,
                    initialStatus = SendSnapshotStatuses.PAUSED,
                    pauseReasonOverride = pauseReason,
                    snapshotIdOverride = dirId,
                )
                // N61/N76: atomic claim verifying the row is STILL the exact snapshot originally read (ABA guard),
                // plus snapshot/queue insert + failed-draft delete in ONE transaction.
                val claimed = container.database.withTransaction {
                    val latest = draftStore.load(key)
                    if (latest == null || latest != row) {
                        false
                    } else {
                        snapshotManager.insertPreparedQueuedSnapshotInTx(snap)
                        val qRow = container.database.queuedSendDao().getBySnapshot(snap.id)
                        if (qRow == null) throw IllegalStateException("队列记录未写入")
                        draftStore.clear(key)
                        txCommittedSnapshotId = snap.id
                        true
                    }
                }
                if (!claimed) {
                    runCatching { if (container.database.sendSnapshotDao().get(snap.id) == null) deleteQueueDir(dirId) }
                    runCatching { refreshFailedDraftsNow() }
                    return@launch
                }
                val items = loadFailedDraftItemsFromDb()
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    failedDrafts.value = items
                    failedDraft.value = items.firstOrNull()?.let { FailedEnqueueDraft(it.text, it.attachments) }
                    localError.value = "已重新加入发送队列并暂停自动发送（请在队列中确认后手动发送）"
                }
            } catch (ce: CancellationException) {
                runCatching { if (container.database.sendSnapshotDao().get(dirId) == null) deleteQueueDir(dirId) }
                throw ce
            } catch (e: Exception) {
                val committedId = txCommittedSnapshotId
                runCatching {
                    if (container.database.sendSnapshotDao().get(committedId ?: dirId) == null) deleteQueueDir(dirId)
                }
                runCatching { refreshFailedDraftsNow() }
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    localError.value = "重试入队失败，失败草稿仍完整保留：${e.message?.take(140) ?: "未知错误"}"
                }
            } finally {
                retryingDraftKeys.remove(key)
            }
        }
    }

    fun enqueueDraft() {
        if (isReservedMarketInput(draft.value)) {
            localError.value = "扩展模板命令不支持排队发送，已保留在输入框。请在空闲时发送并在复核卡确认。"
            return
        }
        val text = draft.value
        val files = staged.value
        if (text.isBlank() && files.isEmpty()) return
        val dirId = UUID.randomUUID().toString()
        val capturedProfile = activeProfile.value
        val capturedProfileId = capturedProfile.id
        val capturedBaseUrl = capturedProfile.baseUrl
        val model = conversation.value?.modelId?.takeIf { it.isNotBlank() } ?: defaultModel.value.takeIf { it.isNotBlank() } ?: capturedProfile.defaultModel
        val th = thinking.value
        val mode = permissionMode.value
        draft.value = ""
        staged.value = emptyList()
        val submitRev = composerRevision.get()
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                enqueueMutex.withLock {
                    data class CapturedEnv(val cred: String, val demo: Boolean, val rev: Long, val prevRun: String?, val leaf: String?, val branchSeq: Long)
                    val before = withContext(Dispatchers.IO) {
                        container.recovered.await()
                        val cred = container.apiKeyStore.credentialVersion(capturedProfileId)
                        val demo = container.settingsStore.demoModeEnabled.first()
                        val rev = container.settingsStore.policySnapshot().revision
                        val prevRun = container.database.agentRunDao().getLatestForConversation(id)?.id
                        val (branchSeq, leaf) = readStableBranchLeaf()
                        CapturedEnv(cred, demo, rev, prevRun, leaf, branchSeq)
                    }
                    val copied = withContext(Dispatchers.IO) { copyForQueue(dirId, files) }
                    afterEnqueueCopyBeforeRecheckHookForTest?.invoke(dirId)
                    withContext(Dispatchers.IO) {
                        val credAfter = container.apiKeyStore.credentialVersion(capturedProfileId)
                        val demoAfter = container.settingsStore.demoModeEnabled.first()
                        val revAfter = container.settingsStore.policySnapshot().revision
                        val profileAfter = activeProfile.value
                        val branchSeqAfter = readStableBranchLeaf().first
                        fun normBase(u: String): String = runCatching { com.example.dalyoko.data.ProviderBaseUrlValidator.normalize(u) }.getOrElse { u }
                        val diffs = mutableListOf<String>()
                        if (profileAfter.id != capturedProfileId || normBase(profileAfter.baseUrl) != normBase(capturedBaseUrl)) diffs += "服务商已切换"
                        if (demoAfter != before.demo) diffs += "离线演示模式已切换"
                        if (revAfter != before.rev) diffs += "权限或工具授权已变化"
                        if (credAfter != before.cred) diffs += "凭据已变化"
                        if (branchSeqAfter != before.branchSeq) diffs += "分支位置已变化"
                        val changed = diffs.isNotEmpty()
                        snapshotManager.createQueuedSnapshot(
                            conversationId = id,
                            draftText = text,
                            draftAttachments = copied,
                            model = model,
                            thinking = th,
                            permissionMode = mode,
                            profileId = capturedProfileId,
                            previousRunId = before.prevRun,
                            expectedLeaf = before.leaf,
                            baseUrlOverride = normBase(capturedBaseUrl),
                            credentialVersionOverride = before.cred,
                            demoModeOverride = before.demo,
                            policyRevisionOverride = before.rev,
                            initialStatus = if (changed) SendSnapshotStatuses.PAUSED else SendSnapshotStatuses.QUEUED,
                            pauseReasonOverride = if (changed) "入队复制附件期间发送环境变化（${diffs.joinToString("、")}），已按入队时环境冻结并暂停，请确认后手动发送" else null,
                            snapshotIdOverride = dirId,
                        )
                        if (!changed && !coordinator.busy(id)) triggerDrain()
                    }
                }
            } catch (cancel: CancellationException) {
                handleFailedEnqueueOutcome(dirId, text, files, submitRev, "加入队列已取消，原草稿已保留")
                throw cancel
            } catch (e: Exception) {
                handleFailedEnqueueOutcome(dirId, text, files, submitRev, e.message?.take(180) ?: "加入队列失败")
            }
        }
    }

    fun removeQueued(id: String) {
        val item = _queued.value.firstOrNull { it.id == id } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            snapshotManager.removeFromQueue(item.id)
            deleteQueueFilesOf(item.attachments)
        }
    }

    fun clearQueue() {
        val items = _queued.value
        viewModelScope.launch(Dispatchers.IO) {
            items.forEach { snapshotManager.removeFromQueue(it.id) }
            items.forEach { deleteQueueFilesOf(it.attachments) }
        }
    }

    val manualSnapshotDiffReview: StateFlow<com.example.dalyoko.harness.ManualSnapshotDiffReview?> =
        container.chatQueueDrainer.pendingManualDiffReview
            .map { r -> if (r != null && r.conversationId == id) r else null }
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                container.chatQueueDrainer.pendingManualDiffReview.value?.takeIf { it.conversationId == id },
            )

    fun confirmManualSnapshotDiffSend(useOriginalBranch: Boolean = true, expectedReviewId: String? = null) {
        viewModelScope.launch {
            try {
                val rid = expectedReviewId ?: manualSnapshotDiffReview.value?.reviewId
                val ok = container.chatQueueDrainer.confirmManualSnapshotDiffAndSend(
                    coordinator,
                    expectedConversationId = id,
                    expectedReviewId = rid,
                    useOriginalBranch = useOriginalBranch,
                )
                if (!ok) {
                    if (container.chatQueueDrainer.pendingManualDiffReview.value == null) {
                        localError.value = "差异确认后未能启动发送，队列项已保留，请检查环境或稍后重试"
                    }
                } else {
                    localError.value = null
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                localError.value = e.message?.take(280) ?: "发送失败，请重试"
            }
        }
    }

    fun cancelManualSnapshotDiffSend() {
        container.chatQueueDrainer.cancelManualSnapshotDiff()
    }

    fun sendQueuedNow(id: String) {
        viewModelScope.launch {
            try {
                val ok = container.chatQueueDrainer.sendSnapshotNow(id, coordinator)
                if (!ok) {
                    if (container.chatQueueDrainer.pendingManualDiffReview.value?.snapshotId == id) {
                        localError.value = null
                    } else {
                        val snap = withContext(Dispatchers.IO) { container.database.sendSnapshotDao().get(id) }
                        localError.value = (snap?.pauseReason ?: "本次未能启动发送，队列项已保留，请检查环境或稍后重试").take(280)
                    }
                } else {
                    localError.value = null
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                localError.value = e.message?.take(280) ?: "发送失败，请重试"
            }
        }
    }

    /** Mid-turn steer: inject into the running turn without aborting the overall task (Codex TurnInputMode.Steer). */
    fun steerDraft() {
        if (isReservedMarketInput(draft.value)) {
            localError.value = "扩展模板命令不支持插话或回合内注入，已保留原输入与当前任务。"
            return
        }
        if (!coordinator.busy(id)) {
            prepare()
            return
        }
        val text = draft.value.trim()
        if (text.isEmpty()) return
        if (staged.value.isNotEmpty()) {
            localError.value = "回合内插话暂不支持附件，请改用 ⚡ 打断发送或排队发送。"
            return
        }
        val hadPendingApproval = coordinator.hasPendingApproval(id)
        if (coordinator.steer(id, text)) {
            draft.value = ""
            viewModelScope.launch {
                uiMessage.emit(
                    if (hadPendingApproval) "已跳过等待中的提问/审批（未执行被拒绝操作），并把你的插话注入下一轮模型"
                    else "插话已提交：将在当前回合下一次模型调用前注入，不中断任务",
                )
            }
        } else {
            // Turn already finishing; fall back to the next-turn queue so nothing is lost.
            enqueueDraft()
            viewModelScope.launch { uiMessage.emit("当前回合即将结束，插话已转入队列自动续发") }
        }
    }

    fun interruptAndSendDraft() {
        if (isReservedMarketInput(draft.value)) {
            localError.value = "扩展模板命令不支持打断发送，已保留原输入与当前运行任务。"
            return
        }
        if (!coordinator.busy(id)) {
            prepare()
            return
        }
        val text = draft.value
        val files = staged.value
        if (text.isBlank() && files.isEmpty()) return
        val submitRev = composerRevision.get()
        viewModelScope.launch {
            executeInterruptDraftInternal(text, files, submitRev, reviewConfirmed = false)
        }
    }

    private suspend fun executeInterruptDraftInternal(
        text: String,
        files: List<AttachmentEntity>,
        expectedRev: Long,
        reviewConfirmed: Boolean,
        frozenPlan: TurnPlan? = null,
        frozenSnapshotId: String? = null,
        expectedRunId: String? = null,
    ) {
        var restoreToken = expectedRev
        sendMutex.withLock {
            try {
                val demo = demoMode.value || container.settingsStore.demoModeEnabled.first()
                hasKey.value = container.apiKeyStore.hasKey(activeProfile.value.id) || demo
                require(hasKey.value) { "请先到设置中为当前服务商保存 API key" }

                val plan = if (frozenPlan != null) {
                    if (frozenSnapshotId != null) frozenPlan.copy(sendSnapshotId = frozenSnapshotId) else frozenPlan
                } else {
                    withContext(Dispatchers.IO) {
                        container.recovered.await()
                        val chat = repo.getConversation(id)
                        require(!created || chat != null) { "会话已删除" }
                        val allRows = repo.getAllMessages(id)
                        val allFiles = container.database.attachmentDao().getByConversation(id)
                        val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: container.settingsStore.defaultModel.first()
                        planTurn(id, chat, allRows, allFiles, text, files, model, thinking.value,
                            permissionMode.value != AgentPermissionMode.CHAT,
                            permissionMode = permissionMode.value, providerProfileId = activeProfile.value.id)
                            .withCheckpointAttachmentSelection(container.database)
                            .withTrialOriginContext(container.database)
                    }
                }
                if (plan.tooLarge) throw IllegalStateException("内容超出本机单次请求预算，请缩短历史范围或取消附件。")

                val targetProfile = container.profileForIdOrNull(plan.providerProfileId)
                    ?: throw IllegalStateException("所选服务商配置不存在或已删除（原任务未停止）")
                if (!demo && targetProfile.type != com.example.dalyoko.data.ProviderType.DEEPSEEK && plan.selectedFiles.any { !it.isImage }) {
                    throw IllegalArgumentException("当前服务商仅支持图片附件，请移除文档附件或切换到 DeepSeek（原任务未停止，草稿已保留）")
                }
                for (af in plan.selectedFiles) {
                    val lp = af.localPath
                    if (lp != null && !File(lp).isFile) {
                        throw IllegalArgumentException("附件文件不存在或不可读：${af.fileName}（原任务未停止，草稿已保留）")
                    }
                }
                if (!demo && plan.selectedFiles.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        container.budgetGate.precheckUnboundedAttachments(
                            poolKey = plan.budgetPoolKey ?: "task:interrupt-precheck",
                            count = plan.selectedFiles.size,
                            label = "本次发送的 ${plan.selectedFiles.size} 个文档/图片附件",
                            poolLimitMicros = null,
                        )
                    }
                }

                val sid = frozenSnapshotId ?: withContext(Dispatchers.IO) { snapshotManager.createFromPlan(plan).id }
                val boundPlan = plan.copy(sendSnapshotId = sid, budgetPoolKey = plan.budgetPoolKey ?: "task:user:${plan.user.id}")

                if (!reviewConfirmed) {
                    val snapRow = withContext(Dispatchers.IO) { container.database.sendSnapshotDao().get(sid) }
                    val reasons = if (demo) emptyList() else computeHighRiskReviewReasons(plan, false, snapRow?.estimatedCostMicros, null)
                    if (reasons.isNotEmpty()) {
                        val profile = container.profileForIdOrNull(plan.providerProfileId)
                        pendingReview.value = PendingSendReview(
                            snapshotId = sid,
                            plan = boundPlan,
                            reasons = reasons,
                            providerLabel = snapRow?.providerLabel ?: profile?.label ?: plan.providerProfileId,
                            endpointHost = snapRow?.endpointHost ?: "",
                            budgetLimitCnyMicros = snapRow?.budgetLimitMicros,
                            estimatedHighCnyMicros = snapRow?.estimatedCostMicros,
                            demoMode = snapRow?.demoMode ?: demo,
                            clearDraftAfterSend = true,
                            draftTextSnapshot = text,
                            stagedSnapshot = files,
                            submitRevision = expectedRev,
                            stopRunningTaskBeforeStart = true,
                            expectedRunIdToInterrupt = coordinator.tasks.value[id]?.runId,
                        )
                        localError.value = null
                        return
                    }
                } else {
                    var envErr = snapshotManager.validate(sid)
                    if (envErr == null) {
                        val snapBudget = withContext(Dispatchers.IO) { container.database.sendSnapshotDao().get(sid)?.budgetLimitMicros }
                        val budgetNow = container.settingsStore.budgetConfigSnapshot().limits.taskLimitMicros
                        if (budgetNow != snapBudget) envErr = "预算上限已变化"
                    }
                    if (envErr != null) {
                        withContext(Dispatchers.IO) { runCatching { container.database.sendSnapshotDao().delete(sid) } }
                        restoreOrSaveFailedComposer(text, files, expectedRev, "打断复核期间环境/权限/分支/预算/附件已变化（${envErr.take(50)}），未执行未确认发送且未停止原任务；草稿已保留或转存")
                        return
                    }
                    if (coordinator.busy(id) && expectedRunId != null && coordinator.tasks.value[id]?.runId != expectedRunId) {
                        withContext(Dispatchers.IO) { runCatching { container.database.sendSnapshotDao().delete(sid) } }
                        restoreOrSaveFailedComposer(text, files, expectedRev, "原运行任务已变化（可能已结束或已被新任务替代），未停止任何当前任务且未发送；请核对后重新操作")
                        return
                    }
                }

                val stopTarget: String? = if (coordinator.busy(id)) coordinator.tasks.value[id]?.runId else null
                beforeInterruptStopHookForTest?.invoke()
                if (coordinator.busy(id)) {
                    if (stopTarget != null) coordinator.stopIfCurrent(id, stopTarget) else coordinator.stop(id)
                    if (!awaitNotBusy()) {
                        restoreOrSaveFailedComposer(text, files, restoreToken, "正在停止当前任务，请稍后再试（草稿与附件已保留）。")
                        return
                    }
                }
                val preStopLeaf = plan.expectedLeaf
                val postConvLeaf = withContext(Dispatchers.IO) {
                    val convNow = repo.getConversation(id)
                    val curLeaf = convNow?.currentLeafId
                    val selfOrSameLeaf = convNow != null && (curLeaf == preStopLeaf || (curLeaf != null && stopTarget != null && container.database.messageDao().get(curLeaf)?.let { m -> m.conversationId == id && m.runId == stopTarget } == true))
                    selfOrSameLeaf to convNow
                }
                if (!postConvLeaf.first || postConvLeaf.second == null) {
                    restoreOrSaveFailedComposer(text, files, restoreToken, "停止原任务期间分支已切换到其他位置，未发送；草稿已保留或转存")
                    return
                }
                val postPlan = withContext(Dispatchers.IO) {
                    val allRows = repo.getAllMessages(id)
                    val allFiles = container.database.attachmentDao().getByConversation(id)
                    planTurn(
                        id, postConvLeaf.second, allRows, allFiles, text, files,
                        plan.preferredModel, plan.thinking, plan.taskMode,
                        permissionMode = plan.permissionMode, providerProfileId = plan.providerProfileId,
                    )
                        .withCheckpointAttachmentSelection(container.database)
                        .withTrialOriginContext(container.database)
                }
                if (postPlan.tooLarge) {
                    restoreOrSaveFailedComposer(text, files, restoreToken, "停止后上下文超出本机单次请求预算，未发送；草稿已保留或转存")
                    return
                }
                val execPlan = postPlan.copy(sendSnapshotId = sid, budgetPoolKey = boundPlan.budgetPoolKey)
                withContext(Dispatchers.IO) {
                    snapshotManager.updateFromPlan(sid, execPlan, clearPreviousRun = false)
                }
                val clearRev = withContext(Dispatchers.Main) {
                    if (composerRevision.get() == expectedRev && !deleted) {
                        draft.value = ""
                        staged.value = emptyList()
                        composerRevision.get()
                    } else Long.MIN_VALUE
                }
                restoreToken = clearRev
                afterInterruptSnapshotBeforeStartHookForTest?.invoke()
                val started = admitAndStart(sid, execPlan, fromQueue = false)
                if (!started) {
                    val reason = localError.value ?: "打断发送未通过准入校验，草稿与附件已保留"
                    restoreOrSaveFailedComposer(text, files, restoreToken, reason)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                restoreOrSaveFailedComposer(text, files, restoreToken, e.message?.take(280) ?: "打断发送失败")
            }
        }
    }

    private suspend fun restoreOrSaveFailedComposer(
        text: String,
        files: List<AttachmentEntity>,
        expectedCurrentRev: Long,
        message: String,
    ) {
        val restoredInComposer = withContext(Dispatchers.Main) {
            if (expectedCurrentRev != Long.MIN_VALUE && composerRevision.get() == expectedCurrentRev && !deleted) {
                if (draft.value != text) draft.value = text
                if (staged.value != files) staged.value = files
                true
            } else false
        }
        var fallbackSaved = true
        if (!restoredInComposer) {
            fallbackSaved = withContext(Dispatchers.IO) {
                val k = runCatching { persistFailedDraftRecordInDb(text, files) }.getOrNull()
                val ok = k != null && runCatching { draftStore.load(k) != null }.getOrDefault(false)
                runCatching { refreshFailedDraftsNow() }
                ok
            }
        }
        withContext(Dispatchers.Main) {
            val suffix = if (!restoredInComposer && !fallbackSaved) "（原草稿写入未入队列表保存失败，请立即复制保留草稿内容）" else ""
            localError.value = (message + suffix).take(280)
        }
    }


    fun setPermissionMode(mode: AgentPermissionMode) {
        viewModelScope.launch {
            taskMode.value = mode != AgentPermissionMode.CHAT
            container.settingsStore.setPermissionMode(mode)
            uiMessage.emit("模式已切换为「${unifiedModeTitle(mode)}」")
        }
    }

    private suspend fun summarizeCompactTranscript(
        path: List<MessageEntity>, focus: String, model: String, profileId: String, demo: Boolean,
    ): String {
        if (demo) {
            val demoChunks = ContextCompactor.buildFullCoverageChunks(path, ContextCompactor.MAX_TRANSCRIPT_CHARS)
            if (demoChunks.size == 1) {
                return coordinator.completeOnce(
                    systemPrompt = ContextCompactor.SYSTEM_PROMPT,
                    userPrompt = ContextCompactor.buildUserPrompt(demoChunks.first(), focus),
                    model = model, thinking = "off", providerProfileId = profileId,
                    budgetKind = com.example.dalyoko.data.budget.AttemptKinds.SUMMARY,
                    budgetPoolKey = taskSharedSummaryPoolKey(), budgetConversationId = id, expectedDemoMode = true,
                )
            }
            // Demo multi-chunk also covers all slices; completeOnce(expectedDemoMode=true) stays local with 0 model calls.
            return ContextCompactor.summarizeLayers(
                chunks = demoChunks, focus = focus,
                summarizePart = { chunk, _, _, f -> coordinator.completeOnce(ContextCompactor.SYSTEM_PROMPT, ContextCompactor.buildUserPrompt(chunk, f), model, providerProfileId = profileId, budgetPoolKey = taskSharedSummaryPoolKey(), budgetConversationId = id, expectedDemoMode = true) },
                mergeSummaries = { combined, f, _ -> coordinator.completeOnce(ContextCompactor.SYSTEM_PROMPT, ContextCompactor.buildUserPrompt(combined, f), model, providerProfileId = profileId, budgetPoolKey = taskSharedSummaryPoolKey(), budgetConversationId = id, expectedDemoMode = true) },
            )
        }
        val chunks = ContextCompactor.buildFullCoverageChunks(path, ContextCompactor.MAX_TRANSCRIPT_CHARS)
        if (chunks.size == 1) {
            return coordinator.completeOnce(
                systemPrompt = ContextCompactor.SYSTEM_PROMPT,
                userPrompt = ContextCompactor.buildUserPrompt(chunks.first(), focus),
                model = model, thinking = "off", providerProfileId = profileId,
                budgetKind = com.example.dalyoko.data.budget.AttemptKinds.SUMMARY,
                budgetPoolKey = taskSharedSummaryPoolKey(), budgetConversationId = id, expectedDemoMode = false,
            )
        }
        return ContextCompactor.summarizeLayers(
            chunks = chunks, focus = focus,
            summarizePart = { chunk, partIndex, totalParts, f ->
                coordinator.completeOnce(
                    systemPrompt = ContextCompactor.PART_SYSTEM_PROMPT,
                    userPrompt = "【第 ${partIndex + 1}/$totalParts 连续片段】\n" + chunk + (if (f.isNotBlank()) "\n\n【用户关注点】\n$f" else ""),
                    model = model, thinking = "off", providerProfileId = profileId,
                    budgetKind = com.example.dalyoko.data.budget.AttemptKinds.SUMMARY,
                    budgetPoolKey = taskSharedSummaryPoolKey(), budgetConversationId = id, expectedDemoMode = false,
                )
            },
            mergeSummaries = { combined, f, isFinalMerge ->
                coordinator.completeOnce(
                    systemPrompt = ContextCompactor.SYSTEM_PROMPT,
                    userPrompt = ContextCompactor.buildUserPrompt(
                        (if (isFinalMerge) "以下为同一长对话全部连续片段的摘要汇总，请合并去重并严格保留所有具体数值、约束、公式、人物设定与承诺、文件路径与决策：\n\n" else "请将以下相邻片段摘要合并为阶段性要点摘要（保留全部具体约束、数值、公式、路径与事件）：\n\n") + combined,
                        if (isFinalMerge) f else "",
                    ),
                    model = model, thinking = "off", providerProfileId = profileId,
                    budgetKind = com.example.dalyoko.data.budget.AttemptKinds.SUMMARY,
                    budgetPoolKey = taskSharedSummaryPoolKey(), budgetConversationId = id, expectedDemoMode = false,
                )
            },
        )
    }

    fun compactContext(focus: String = "") {
        if (_compacting.value || coordinator.busy(id)) {
            localError.value = if (coordinator.busy(id)) "请先停止当前生成，再执行 /compact 压缩上下文" else "正在执行压缩，请稍候"
            return
        }
        clearError()
        _compacting.value = true
        viewModelScope.launch {
            try {
                container.recovered.await()
                val chat = repo.getConversation(id)
                val expectedLeaf = chat?.currentLeafId
                val allRows = repo.getAllMessages(id)
                val branchPath = reconstructPath(allRows, expectedLeaf)
                require(branchPath.size >= 4) { "当前分支只有 ${branchPath.size} 条消息，少于 4 条时无需压缩" }
                val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: defaultModel.value
                val profileId = activeProfile.value.id
                val demo = demoMode.value || container.settingsStore.demoModeEnabled.first()
                val cacheKey = expectedLeaf?.let { PrewarmCacheKey(it, model, profileId, demo) }
                val cached = if (
                    focus.isBlank() && cacheKey != null && prewarmDoneKey == cacheKey &&
                    prewarmedSummary != null && canReusePrewarmedSummary(prewarmedEntry, branchPath)
                ) {
                    prewarmedSummary
                } else null
                prewarmedSummary = null
                prewarmedEntry = null
                prewarmDoneKey = null
                val summary = cached ?: withContext(Dispatchers.IO) {
                    withTimeout(600_000L) {
                        summarizeCompactTranscript(branchPath, focus, model, profileId, demo)
                    }
                }
                val nowMs = System.currentTimeMillis()
                val recentUsers = ContextCompactor.selectRecentUserContents(branchPath)
                val recentTurnEntries = selectSegmentsForSummary(branchPath, emptyList(), keepRecentTurns = 3).recentTurnEntries
                val pinsSnapshot = withContext(Dispatchers.IO) {
                    val disabled = container.settingsStore.disabledContextPinIds.first()
                    container.database.contextPinDao().getByConversation(id).filter { it.id !in disabled }
                }
                val pinnedBlock = if (pinsSnapshot.isEmpty()) "" else buildString {
                    append("\n\n<固定约束（跨压缩保留）>\n")
                    pinsSnapshot.forEach { append("- ").append(it.text).append('\n') }
                    append("</固定约束>")
                }
                val rootUser = MessageEntity(
                    id = UUID.randomUUID().toString(),
                    conversationId = id,
                    parentId = null,
                    role = MessageRoles.USER,
                    content = ContextCompactor.checkpointUserContent(summary + pinnedBlock, branchPath.size, expectedLeaf, recentUsers, recentTurnEntries),
                    provider = profileId,
                    model = model,
                    createdAt = nowMs,
                    status = "COMPLETED",
                )
                val ack = MessageEntity(
                    id = UUID.randomUUID().toString(),
                    conversationId = id,
                    parentId = rootUser.id,
                    role = MessageRoles.ASSISTANT,
                    content = ContextCompactor.CHECKPOINT_ACK,
                    provider = profileId,
                    model = model,
                    createdAt = nowMs + 1,
                    status = "COMPLETED",
                )
                withContext(Dispatchers.IO) {
                    val priorMeta = branchPath.firstOrNull()?.let { root ->
                        container.database.contextCheckpointMetaDao().getByRootMessageId(root.id)?.takeIf { it.conversationId == id }
                    }
                    val priorItems = priorMeta?.summaryItemsJson?.let { raw ->
                        runCatching { v6Json.decodeFromString<List<SummarySourceItem>>(raw) }.getOrNull()
                    }.orEmpty()
                    val newItem = SummarySourceItem(
                        label = "压缩摘要（前序 ${branchPath.size} 条）",
                        text = summary.take(500),
                        sourceMessageIds = branchPath.map { it.id },
                        segmentKey = null,
                        sourceBranchLeafId = expectedLeaf,
                    )
                    val mergedItems = (priorItems + newItem).distinctBy { it.label to it.text }.takeLast(60)
                    val toolGroupsJson = priorMeta?.selectedToolGroupsJson
                        ?: com.example.dalyoko.harness.ContextToolGroups.UNRESTRICTED_SENTINEL_JSON
                    val attIdsJson = priorMeta?.selectedAttachmentIdsJson ?: "[]"
                    val metaEntity = ContextCheckpointMetaEntity(
                        id = rootUser.id, conversationId = id, sourceLeafId = expectedLeaf, rootMessageId = rootUser.id,
                        summaryItemsJson = v6Json.encodeToString(mergedItems),
                        selectedToolGroupsJson = toolGroupsJson,
                        selectedAttachmentIdsJson = attIdsJson,
                        recentTurns = priorMeta?.recentTurns ?: 3,
                        v4InputTokens = branchPath.sumOf { it.content.length.toLong() } / 4L,
                        v6InputTokens = rootUser.content.length.toLong() / 4L,
                        createdAt = nowMs,
                    )
                    withBranchSwitchSeq {
                        container.database.withTransaction {
                            val current = repo.getConversation(id)
                            require(current?.currentLeafId == expectedLeaf) { "压缩期间分支已变化，未写入检查点，请重试" }
                            container.database.messageDao().insertAll(listOf(rootUser, ack))
                            container.database.conversationDao().updateLeaf(id, ack.id, nowMs + 1)
                            container.database.contextCheckpointMetaDao().upsert(metaEntity)
                        }
                    }
                }
                uiMessage.emit("已压缩 ${branchPath.size} 条历史为新分支（旧分支完整保留在分支树中）")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                localError.value = e.message?.take(200) ?: "上下文压缩失败"
            } finally {
                _compacting.value = false
            }
        }
    }

    private fun triggerDrain() {
        container.chatQueueDrainer.kick(id, coordinator)
    }

    private fun scheduleQueueCleanup(snapshotId: String, plan: TurnPlan, expectedRunId: String? = null) {
        val dirs = plan.files.mapNotNull { a ->
            a.localPath?.let { File(it).canonicalFile.parentFile }
        }.distinct().filter { it.parentFile?.name == "queued-drafts" }
        if (dirs.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val runId = expectedRunId ?: coordinator.tasks.value[id]?.runId
            var committed = false
            for (i in 0 until 100) {
                val st = coordinator.tasks.value[id]
                if (st != null && st.runId == runId && (st.saved || !st.running)) {
                    committed = st.saved
                    break
                }
                delay(200)
            }
            if (committed) dirs.forEach { runCatching { it.deleteRecursively() } }
        }
    }

    private fun deleteQueueFilesOf(files: List<AttachmentEntity>) {
        files.mapNotNull { it.localPath?.let { p -> File(p).canonicalFile.parentFile } }
            .distinct()
            .filter { it.parentFile?.name == "queued-drafts" }
            .forEach { runCatching { it.deleteRecursively() } }
    }

    private suspend fun awaitNotBusy(timeoutMs: Long = 4_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (coordinator.busy(id)) {
            currentCoroutineContext().ensureActive()
            if (System.currentTimeMillis() >= deadline) return false
            delay(60)
        }
        return true
    }

    private fun copyForQueue(itemId: String, files: List<AttachmentEntity>): List<AttachmentEntity> {
        if (files.isEmpty()) return emptyList()
        val dir = queueDir(itemId).apply { mkdirs() }
        val root = File(container.context.filesDir, "queued-drafts").canonicalFile
        return try {
            files.map { a ->
                val src = a.localPath?.let { File(it).canonicalFile }
                if (src != null && src.isFile) {
                    val copy = File(dir, UUID.randomUUID().toString())
                    require(copy.canonicalFile.parentFile?.parentFile == root) { "队列附件目录无效" }
                    src.copyTo(copy, overwrite = true)
                    a.copy(id = UUID.randomUUID().toString(), localPath = copy.absolutePath)
                } else a
            }
        } catch (t: Throwable) {
            dir.deleteRecursively()
            throw t
        }
    }

    private fun queueDir(itemId: String): File =
        File(File(container.context.filesDir, "queued-drafts"), itemId)

    private fun deleteQueueDir(itemId: String) {
        runCatching { queueDir(itemId).deleteRecursively() }
    }

    val contextPins: StateFlow<List<ContextPinEntity>> = container.database.contextPinDao().observeByConversation(id)
        .stateIn(viewModelScope, sharing, emptyList())
    val contextRefs: StateFlow<List<ContextReferenceEntity>> = container.database.contextReferenceDao().observeByConversation(id)
        .stateIn(viewModelScope, sharing, emptyList())
    val scheduledTasks: StateFlow<List<ScheduledTaskEntity>> = container.persistentTaskScheduler.observeByConversation(id)
        .stateIn(viewModelScope, sharing, emptyList())
    val allScheduledTasks: StateFlow<List<ScheduledTaskEntity>> = container.persistentTaskScheduler.observeAll()
        .stateIn(viewModelScope, sharing, emptyList())
    val contextEditorDraft = MutableStateFlow(ContextEditorDraft())
    val contextPreviewTick = MutableStateFlow(0)
    private val v6Json = Json { ignoreUnknownKeys = true }

    val lastCheckpointSummaryItems: StateFlow<List<SummarySourceItem>> =
        container.database.contextCheckpointMetaDao().observeByConversation(id)
            .map { rows ->
                rows.firstOrNull()?.let { row ->
                    runCatching { v6Json.decodeFromString<List<SummarySourceItem>>(row.summaryItemsJson) }.getOrDefault(emptyList())
                }.orEmpty()
            }.stateIn(viewModelScope, sharing, emptyList())

    fun addPin(text: String, sourceMessageId: String? = null) {
        if (text.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val branchLeaf = if (sourceMessageId != null) findBranchLeafOfMessage(sourceMessageId) else conversation.value?.currentLeafId
                container.database.contextPinDao().upsert(
                    ContextPinEntity(UUID.randomUUID().toString(), id, text.take(500), sourceMessageId, branchLeaf, System.currentTimeMillis()),
                )
                contextPreviewTick.value += 1
            }
        }
    }

    val disabledPinIds: StateFlow<Set<String>> = container.settingsStore.disabledContextPinIds
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    fun updatePinText(pinId: String, newText: String) {
        if (newText.isBlank()) { localError.value = "固定事实内容不能为空"; return }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val existing = container.database.contextPinDao().getByConversation(id).firstOrNull { it.id == pinId } ?: return@runCatching
                container.database.contextPinDao().upsert(existing.copy(text = newText.trim().take(500)))
                contextPreviewTick.value += 1
            }
        }
    }

    fun setPinDisabled(pinId: String, disabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.settingsStore.setContextPinDisabled(pinId, disabled); contextPreviewTick.value += 1 }
        }
    }

    fun deletePin(pinId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.database.contextPinDao().deleteById(pinId); contextPreviewTick.value += 1 }
        }
    }

    private suspend fun findBranchLeafOfMessage(messageId: String): String? {
        val msg = container.database.messageDao().get(messageId) ?: return null
        val rows = container.database.messageDao().getByConversation(id)
        val curLeaf = repo.getConversation(id)?.currentLeafId
        if (curLeaf != null && reconstructPath(rows, curLeaf).any { it.id == messageId }) return curLeaf
        val childrenParents = rows.mapNotNull { it.parentId }.toSet()
        return rows.filter { it.id !in childrenParents && it.id != messageId }.firstOrNull { leaf ->
            reconstructPath(rows, leaf.id).any { it.id == messageId }
        }?.id ?: messageId
    }

    fun toggleExplicitMessageRef(messageId: String, branchLeafId: String?, label: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val existing = container.database.contextReferenceDao().getByKind(id, ContextReferenceKinds.MESSAGE)
                    .firstOrNull { it.targetId == messageId }
                if (existing != null) container.database.contextReferenceDao().deleteById(existing.id)
                else container.database.contextReferenceDao().upsert(
                    ContextReferenceEntity(UUID.randomUUID().toString(), id, ContextReferenceKinds.MESSAGE, messageId, branchLeafId, label, System.currentTimeMillis()),
                )
                contextPreviewTick.value += 1
            }
        }
    }

    fun toggleAttachmentInEditor(attachmentId: String) {
        val cur = contextEditorDraft.value
        val next = if (attachmentId in cur.selectedAttachmentIds) cur.selectedAttachmentIds - attachmentId else cur.selectedAttachmentIds + attachmentId
        contextEditorDraft.value = cur.copy(selectedAttachmentIds = next)
    }

    fun setEditorFocus(focus: String) { contextEditorDraft.value = contextEditorDraft.value.copy(focus = focus) }
    fun setEditorRecentTurns(n: Int) { contextEditorDraft.value = contextEditorDraft.value.copy(recentTurns = n.coerceIn(1, 12)) }
    fun setEditorBrowseBranch(leafId: String?) { contextEditorDraft.value = contextEditorDraft.value.copy(browseLeafId = leafId) }
    fun toggleEditorToolGroup(key: String) {
        val cur = contextEditorDraft.value.selectedToolGroups
        val next = if (key in cur) cur - key else cur + key
        contextEditorDraft.value = contextEditorDraft.value.copy(selectedToolGroups = next)
    }
    fun toggleEditorSegment(segmentKey: String) {
        val cur = contextEditorDraft.value.explicitSegmentKeys
        if (segmentKey in cur) {
            contextEditorDraft.value = contextEditorDraft.value.copy(explicitSegmentKeys = cur - segmentKey)
        } else {
            if (cur.size >= MAX_EDITOR_SUMMARY_SEGMENTS) {
                localError.value = "最多同时显式选择 $MAX_EDITOR_SUMMARY_SEGMENTS 个摘要段，请先取消部分已选段（当前已选 ${cur.size} 段，不会静默截断）"
                return
            }
            contextEditorDraft.value = contextEditorDraft.value.copy(explicitSegmentKeys = cur + segmentKey)
        }
        contextPreviewTick.value += 1
    }

    private data class EditorPreviewInputs(
        val bundle: CheckpointBundle,
        val selection: SegmentSelection,
        val branchMessageCount: Int,
        val segmentCount: Int,
        val cachedCount: Int,
        val explicitRefCount: Int,
        val selectionWarning: String?,
    )

    private suspend fun loadEditorPinsAndRefs(expectedLeaf: String?): Pair<List<ContextPinEntity>, List<Pair<MessageEntity, String>>> {
        val disabled = container.settingsStore.disabledContextPinIds.first()
        val pins = container.database.contextPinDao().getByConversation(id).filter { it.id !in disabled }
        val explicitRefs = withContext(Dispatchers.IO) {
            container.database.contextReferenceDao().getByKind(id, ContextReferenceKinds.MESSAGE).mapNotNull { ref ->
                container.database.messageDao().get(ref.targetId)?.let { m -> m to (ref.branchLeafId ?: expectedLeaf ?: "") }
            }
        }
        return pins to explicitRefs
    }

    private suspend fun buildEditorPreviewInputs(): EditorPreviewInputs = withContext(Dispatchers.Default) {
        val allRows = repo.getAllMessages(id)
        val leaf = repo.getConversation(id)?.currentLeafId
        val branchPath = reconstructPath(allRows, leaf)
        val segs = buildSegments(branchPath)
        val draft = contextEditorDraft.value
        val matchedExplicit = segs.count { it.segmentKey in draft.explicitSegmentKeys }
        val warning = if (matchedExplicit > MAX_EDITOR_SUMMARY_SEGMENTS) {
            "已显式勾选 $matchedExplicit 个摘要段，超过上限 $MAX_EDITOR_SUMMARY_SEGMENTS 段，请取消部分勾选后再生成（不会静默截断已选段）"
        } else null
        val sel = selectSegmentsForSummary(
            path = branchPath, segments = segs, focus = draft.focus,
            explicitSegmentKeys = if (warning != null) emptySet() else draft.explicitSegmentKeys,
            keepRecentTurns = draft.recentTurns, maxSummarySegments = MAX_EDITOR_SUMMARY_SEGMENTS,
        )
        val previewDemo = demoMode.value || container.settingsStore.demoModeEnabled.first()
        val profileId = activeProfile.value.id
        val model = repo.getConversation(id)?.modelId?.takeIf { it.isNotBlank() } ?: defaultModel.value
        val lookupKeys = sel.toSummarize.map {
            segmentSummaryCacheKey(it.segmentKey, previewDemo, profileId, model, CURRENT_SUMMARY_POLICY_VERSION)
        }
        val cached = if (lookupKeys.isEmpty()) emptyList() else container.database.segmentSummaryDao().getByKeys(lookupKeys)
        val cachedByKey = cached.associateBy { it.segmentKey }
        val (pins, explicitRefs) = loadEditorPinsAndRefs(leaf)
        val estSummaryItems = sel.toSummarize.map { seg ->
            SummarySourceItem(
                seg.title,
                cachedByKey[segmentSummaryCacheKey(seg.segmentKey, previewDemo, profileId, model, CURRENT_SUMMARY_POLICY_VERSION)]?.summary ?: ("摘要".repeat(80)),
                seg.messageIds, seg.segmentKey, leaf,
            )
        }
        val bundle = EditableContextEngine.buildCheckpointBundle(
            branchPath = branchPath, pins = pins, explicitRefs = explicitRefs,
            recentUserOriginals = sel.recentUserOriginals, summaryItems = estSummaryItems,
            previousLeafId = leaf, compressedCount = branchPath.size, recentTurnEntries = sel.recentTurnEntries,
        )
        EditorPreviewInputs(bundle, sel, branchPath.size, segs.size, cached.size, explicitRefs.size, warning)
    }

    internal suspend fun computePreviewBundle(): Pair<CheckpointBundle, SegmentSelection> {
        val d = buildEditorPreviewInputs()
        return d.bundle to d.selection
    }

    suspend fun computeContextPreview(): ContextPreview {
        val d = buildEditorPreviewInputs()
        return ContextPreview(
            branchMessageCount = d.branchMessageCount,
            segmentCount = d.segmentCount,
            selectedSegmentCount = d.selection.toSummarize.size,
            cachedSegmentCount = d.cachedCount,
            v4Tokens = d.bundle.v4InputTokens,
            estimatedV6Tokens = d.bundle.v6InputTokens,
            reductionRatio = d.bundle.reductionRatio,
            explicitRefCount = d.explicitRefCount,
            selectionWarning = d.selectionWarning,
        )
    }

    private fun summarizeSegmentLocally(seg: ConversationSegment): String {
        val lines = seg.transcript.lines().filter { it.isNotBlank() }.take(8)
        return lines.joinToString("；") { it.take(60) }.take(260).ifBlank { seg.title }
    }

    fun runEditableCompact(onDone: (String) -> Unit = {}) {
        if (_compacting.value || coordinator.busy(id)) {
            localError.value = "当前正在运行或压缩，请先停止后再生成可编辑上下文"
            return
        }
        _compacting.value = true
        clearError()
        viewModelScope.launch {
            try {
                container.recovered.await()
                val chat = repo.getConversation(id)
                val expectedLeaf = chat?.currentLeafId
                val allRows = repo.getAllMessages(id)
                val branchPath = reconstructPath(allRows, expectedLeaf)
                require(branchPath.isNotEmpty()) { "当前分支为空，无需压缩" }
                val draft = contextEditorDraft.value
                val segments = buildSegments(branchPath)
                val explicitCount = segments.count { it.segmentKey in draft.explicitSegmentKeys }
                if (explicitCount > MAX_EDITOR_SUMMARY_SEGMENTS) {
                    throw IllegalArgumentException("已显式勾选 $explicitCount 个摘要段，超过上限 $MAX_EDITOR_SUMMARY_SEGMENTS 段，请减少勾选后再生成（未发起任何摘要请求）")
                }
                val (pins, explicitRefs) = loadEditorPinsAndRefs(expectedLeaf)
                val sel = selectSegmentsForSummary(
                    path = branchPath, segments = segments, focus = draft.focus,
                    explicitSegmentKeys = draft.explicitSegmentKeys, keepRecentTurns = draft.recentTurns,
                    maxSummarySegments = MAX_EDITOR_SUMMARY_SEGMENTS,
                )
                val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: defaultModel.value
                val profileId = activeProfile.value.id
                val demo = demoMode.value || container.settingsStore.demoModeEnabled.first()
                val (summaryItems, stats) = SegmentSummarizer.summarizeWithCache(
                    segments = sel.toSummarize,
                    branchLeafId = expectedLeaf,
                    cacheLookup = { key ->
                        container.database.segmentSummaryDao().getByKey(
                            segmentSummaryCacheKey(key, demo, profileId, model, CURRENT_SUMMARY_POLICY_VERSION),
                        )?.let { SegmentSummarizer.CachedSummary(it.summary) }
                    },
                    cacheStore = { seg, summary ->
                        val nowMs = System.currentTimeMillis()
                        container.database.segmentSummaryDao().upsert(
                            SegmentSummaryEntity(
                                segmentKey = segmentSummaryCacheKey(seg.segmentKey, demo, profileId, model, CURRENT_SUMMARY_POLICY_VERSION),
                                nodeIdsJson = v6Json.encodeToString(seg.nodeKeys),
                                sourceMessageIdsJson = v6Json.encodeToString(seg.messageIds),
                                title = seg.title,
                                summary = summary,
                                keywords = seg.keywords.joinToString(" "),
                                createdAt = nowMs,
                                updatedAt = nowMs,
                            ),
                        )
                    },
                    generate = { seg ->
                        if (demo) summarizeSegmentLocally(seg) else withContext(Dispatchers.IO) {
                            withTimeout(120_000L) {
                                coordinator.completeOnce(
                                    systemPrompt = "你是段落要点提炼器。把给定的一段对话提炼为不超过 220 字的要点，保留约束数值、结论与文件路径，只输出正文。",
                                    userPrompt = seg.transcript,
                                    model = model, thinking = "off", providerProfileId = profileId,
                                    budgetKind = com.example.dalyoko.data.budget.AttemptKinds.SUMMARY,
                                    budgetPoolKey = taskSharedSummaryPoolKey(), budgetConversationId = id,
                                    expectedDemoMode = demo,
                                )
                            }
                        }
                    },
                    isLocalGenerate = demo,
                )
                val bundle = EditableContextEngine.buildCheckpointBundle(
                    branchPath = branchPath, pins = pins, explicitRefs = explicitRefs,
                    recentUserOriginals = sel.recentUserOriginals, summaryItems = summaryItems,
                    previousLeafId = expectedLeaf, compressedCount = branchPath.size,
                    recentTurnEntries = sel.recentTurnEntries,
                )
                val nowMs = System.currentTimeMillis()
                val rootUser = MessageEntity(
                    id = UUID.randomUUID().toString(), conversationId = id, parentId = null,
                    role = MessageRoles.USER, content = bundle.rootUserText, provider = profileId, model = model,
                    createdAt = nowMs, status = "COMPLETED",
                )
                val ack = MessageEntity(
                    id = UUID.randomUUID().toString(), conversationId = id, parentId = rootUser.id,
                    role = MessageRoles.ASSISTANT, content = ContextCompactor.CHECKPOINT_ACK, provider = profileId, model = model,
                    createdAt = nowMs + 1, status = "COMPLETED",
                )
                withContext(Dispatchers.IO) {
                    withBranchSwitchSeq {
                        container.database.withTransaction {
                            val current = repo.getConversation(id)
                            require(current?.currentLeafId == expectedLeaf) { "生成期间分支已变化，未写入检查点，请重试" }
                            container.database.messageDao().insertAll(listOf(rootUser, ack))
                            container.database.conversationDao().updateLeaf(id, ack.id, nowMs + 1)
                            container.database.contextCheckpointMetaDao().upsert(
                                ContextCheckpointMetaEntity(
                                    id = rootUser.id, conversationId = id, sourceLeafId = expectedLeaf, rootMessageId = rootUser.id,
                                    summaryItemsJson = v6Json.encodeToString(summaryItems),
                                    selectedToolGroupsJson = v6Json.encodeToString(draft.selectedToolGroups.toList()),
                                    selectedAttachmentIdsJson = v6Json.encodeToString(draft.selectedAttachmentIds.toList()),
                                    recentTurns = draft.recentTurns, v4InputTokens = bundle.v4InputTokens, v6InputTokens = bundle.v6InputTokens,
                                    createdAt = nowMs,
                                ),
                            )
                        }
                    }
                }
                val genDesc = if (stats.localGenerated > 0 && stats.modelCallsMade == 0) {
                    "本地截取生成 ${stats.localGenerated} 段（离线演示 0 次模型调用）"
                } else {
                    "新摘要模型调用 ${stats.modelCallsMade} 次" + if (stats.localGenerated > 0) "，本地生成 ${stats.localGenerated} 段" else ""
                }
                val msgText = "可编辑上下文已生成：${reductionSummaryText(bundle.reductionRatio)}（输入约 ${bundle.v6InputTokens}/${bundle.v4InputTokens} tok），分段 ${stats.totalSegments} 段（缓存复用 ${stats.cacheHits} 段，$genDesc），摘要条目 ${summaryItems.size} 条均可跳原文。"
                withContext(Dispatchers.Main) { onDone(msgText); uiMessage.emit(msgText) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                val msgText = e.message?.take(200) ?: "可编辑上下文生成失败"
                localError.value = msgText
                withContext(Dispatchers.Main) { onDone("未完成：$msgText") }
            } finally {
                _compacting.value = false
            }
        }
    }

    fun jumpToSourceMessage(messageId: String, branchLeafId: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val rows = repo.getAllMessages(id)
                val targetMsg = rows.firstOrNull { it.id == messageId } ?: container.database.messageDao().get(messageId)
                if (targetMsg == null) {
                    localError.value = "未找到该原文消息（可能已被清理）"
                    return@runCatching
                }
                val curLeaf = repo.getConversation(id)?.currentLeafId
                val effectiveBranch = branchLeafId?.takeIf { bl -> rows.any { it.id == bl } } ?: run {
                    val candidates = rows.filter { it.id != curLeaf }
                    candidates.firstOrNull { cand -> reconstructPath(rows, cand.id).any { it.id == messageId } }?.id ?: messageId
                }
                val branchRows = reconstructPath(rows, effectiveBranch)
                val finalLeaf = if (branchRows.any { it.id == messageId }) messageId else effectiveBranch
                withBranchSwitchSeq {
                    container.database.conversationDao().updateLeaf(id, finalLeaf, System.currentTimeMillis())
                }
                withContext(Dispatchers.Main) { uiMessage.emit("已跳转定位到原文消息 ${messageId.take(8)}（非破坏切换分支锚点，可随时切回）") }
            }
        }
    }

    private var editorSeededBranchRootId: String? = null

    suspend fun loadContextEditorDefaults() = withContext(Dispatchers.IO) {
        container.recovered.await()
        val chat = repo.getConversation(id)
        val branchPath = reconstructPath(repo.getAllMessages(id), chat?.currentLeafId)
        val root = branchPath.firstOrNull() ?: return@withContext
        if (editorSeededBranchRootId == root.id) return@withContext
        editorSeededBranchRootId = root.id
        val meta = container.database.contextCheckpointMetaDao().getByRootMessageId(root.id)?.takeIf { it.conversationId == id } ?: return@withContext
        val priorGroups = (ScheduledTaskPayloadCodec.parseToolScope(meta.selectedToolGroupsJson) as? ToolScope.Restricted)?.groupKeys
        val priorAtts = runCatching {
            val arr = Json.parseToJsonElement(meta.selectedAttachmentIdsJson) as? kotlinx.serialization.json.JsonArray
            arr.orEmpty().mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.filter { it.isNotBlank() }.toSet()
        }.getOrDefault(emptySet())
        contextEditorDraft.value = contextEditorDraft.value.copy(
            selectedToolGroups = priorGroups ?: ContextToolGroups.ALL.map { it.key }.toSet(),
            selectedAttachmentIds = priorAtts,
            recentTurns = meta.recentTurns.coerceIn(1, 12),
        )
    }

    suspend fun loadSourcePeek(messageId: String, branchLeafId: String? = null): List<MessageEntity> = withContext(Dispatchers.IO) {
        val rows = repo.getAllMessages(id)
        val target = rows.firstOrNull { it.id == messageId }
            ?: container.database.messageDao().get(messageId)?.takeIf { it.conversationId == id }
            ?: return@withContext emptyList()
        val curLeaf = repo.getConversation(id)?.currentLeafId
        val effectiveBranch = branchLeafId?.takeIf { bl -> rows.any { it.id == bl } } ?: run {
            val candidates = rows.filter { it.id != curLeaf }
            candidates.firstOrNull { cand -> reconstructPath(rows, cand.id).any { it.id == messageId } }?.id ?: target.id
        }
        val pathRows = reconstructPath(rows, effectiveBranch)
        val idx = pathRows.indexOfFirst { it.id == target.id }
        if (idx >= 0) pathRows.subList(maxOf(0, idx - 20), minOf(pathRows.size, idx + 21)) else listOf(target)
    }

    fun continueFromSourceMessage(messageId: String, branchLeafId: String? = null) {
        jumpToSourceMessage(messageId, branchLeafId)
    }

    private suspend fun cleanupUnreferencedScheduledBatch(batchId: String): com.example.dalyoko.harness.BatchCleanupDecision {
        val batchDir = File(File(container.context.filesDir, "scheduled-drafts"), batchId)
        return com.example.dalyoko.harness.cleanupBatchOnlyIfUnreferenced(
            batchDir,
            countTaskRefs = {
                container.database.query(
                    "SELECT COUNT(*) FROM scheduled_tasks WHERE attachmentRefsJson LIKE ?",
                    arrayOf("%$batchId%"),
                ).use { c -> if (c.moveToFirst()) c.getLong(0) else throw IllegalStateException("引用计数查询无返回行") }
            },
            countSnapshotRefs = {
                container.database.query(
                    "SELECT COUNT(*) FROM send_snapshots WHERE attachmentManifestJson LIKE ?",
                    arrayOf("%$batchId%"),
                ).use { c -> if (c.moveToFirst()) c.getLong(0) else throw IllegalStateException("引用计数查询无返回行") }
            },
        )
    }

    private val persistentScheduleEnqueueInProgress = AtomicBoolean(false)

    fun enqueueCurrentDraftToPersistentSchedule() {
        val text = draft.value
        val files = staged.value
        val submitRev = composerRevision.get()
        if (text.isBlank() && files.isEmpty()) { localError.value = "草稿为空，无法加入持久队列"; return }
        if (!persistentScheduleEnqueueInProgress.compareAndSet(false, true)) {
            localError.value = "正在加入持久队列，请勿重复点击"
            return
        }
        val batchId = UUID.randomUUID().toString()
        val capturedMode = permissionMode.value
        val modeStorageKey = capturedMode.storageKey
        val thinkingForTask = thinking.value
        val profileId = activeProfile.value.id
        val modelForTask = conversation.value?.modelId?.takeIf { it.isNotBlank() } ?: defaultModel.value
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val policyRev0 = container.settingsStore.policySnapshot().revision
                    val root = File(container.context.filesDir, "scheduled-drafts").canonicalFile
                    val batchDir = File(root, batchId).canonicalFile
                    require(batchDir.parentFile == root) { "持久任务附件目录无效" }
                    if (files.isNotEmpty()) batchDir.mkdirs()
                    val durableAtts = ArrayList<AttachmentEntity>()
                    val refsJson = kotlinx.serialization.json.buildJsonArray {
                        for (a in files) {
                            val src = a.localPath?.let { File(it) }
                            require(src != null && src.isFile) { "附件不存在或已失效：${a.fileName}" }
                            val dest = File(batchDir, a.id)
                            src.copyTo(dest, overwrite = false)
                            require(dest.isFile && dest.length() == src.length()) { "附件持久复制不完整：${a.fileName}" }
                            durableAtts += a.copy(localPath = dest.absolutePath, sizeBytes = dest.length())
                            add(
                                kotlinx.serialization.json.buildJsonObject {
                                    put("kind", kotlinx.serialization.json.JsonPrimitive("durable"))
                                    put("id", kotlinx.serialization.json.JsonPrimitive(a.id))
                                    put("fileName", kotlinx.serialization.json.JsonPrimitive(a.fileName))
                                    put("mimeType", kotlinx.serialization.json.JsonPrimitive(a.mimeType ?: "application/octet-stream"))
                                    put("sizeBytes", kotlinx.serialization.json.JsonPrimitive(dest.length()))
                                    put("localPath", kotlinx.serialization.json.JsonPrimitive(dest.absolutePath))
                                    put("isImage", kotlinx.serialization.json.JsonPrimitive(a.isImage))
                                },
                            )
                        }
                    }.toString()
                    afterScheduledDraftCopyHookForTest?.invoke()
                    // T19 / Section 9: use the single immutable captured permissionMode everywhere; never re-read modeEnum later.
                    val modeEnum = capturedMode
                    container.database.withTransaction {
                        val envChanged = permissionMode.value != capturedMode ||
                            activeProfile.value.id != profileId ||
                            container.settingsStore.policySnapshot().revision != policyRev0
                        val existingChat = container.database.conversationDao().get(id)
                        val taskNowMs = System.currentTimeMillis()
                        val convForTask = existingChat ?: com.example.dalyoko.data.local.ConversationEntity(
                            id = id,
                            title = text.replace(Regex("\\s+"), " ").take(30).ifBlank { "持久任务会话" },
                            currentLeafId = null,
                            modelId = modelForTask,
                            createdAt = taskNowMs,
                            updatedAt = taskNowMs,
                        ).also { row -> container.database.conversationDao().insert(row) }
                        val baseTurnPlan = planTurn(
                            id = id, conversation = convForTask,
                            all = container.database.messageDao().getByConversation(id),
                            attachments = container.database.attachmentDao().getByConversation(id),
                            text = text, drafts = durableAtts, model = modelForTask,
                            thinking = thinkingForTask, taskMode = modeEnum != AgentPermissionMode.CHAT,
                            permissionMode = modeEnum, providerProfileId = profileId,
                        ).copy(budgetPoolKey = "task:scheduled:draft-$batchId")
                        val snapCreated = snapshotManager.createFromPlan(
                            baseTurnPlan,
                            status = if (envChanged) SendSnapshotStatuses.PAUSED else SendSnapshotStatuses.PREPARED,
                            ensureBudgetPool = false,
                        )
                        val snap = if (envChanged) {
                            snapCreated.copy(pauseReason = "创建持久任务期间权限或服务商环境变化：已按确认时权限冻结并暂停快照，任务保持待确认需核对后手动执行").also {
                                container.database.sendSnapshotDao().upsert(it)
                            }
                        } else snapCreated
                        val entity = container.persistentTaskScheduler.enqueue(
                            conversationId = id, draftText = text,
                            title = text.take(24).ifBlank { "附件任务" },
                            attachmentRefsJson = refsJson,
                            branchLeafId = convForTask.currentLeafId,
                            providerProfileId = profileId,
                            model = modelForTask,
                            permissionMode = modeStorageKey,
                            snapshotId = snap.id,
                            initialState = ScheduleStates.PENDING_CONFIRM,
                        )
                        val cfg = container.settingsStore.budgetConfigSnapshot()
                        val nowMs = System.currentTimeMillis()
                        container.database.budgetDao().insertPoolIgnore(
                            com.example.dalyoko.data.local.BudgetPoolEntity(
                                poolKey = "task:scheduled:${entity.id}",
                                limitMicros = snap.budgetLimitMicros ?: cfg.limits.taskLimitMicros,
                                maxRequests = cfg.limits.taskMaxRequests,
                                createdAt = nowMs, updatedAt = nowMs,
                            ),
                        )
                    }
                }
                if (composerRevision.get() == submitRev) {
                    draft.value = ""
                    staged.value = emptyList()
                    withContext(Dispatchers.IO) {
                        val draftRoot = File(container.context.cacheDir, "drafts").canonicalFile
                        files.forEach { a ->
                            val orig = a.localPath?.let { runCatching { File(it).canonicalFile }.getOrNull() }
                            if (orig != null && orig.parentFile == draftRoot) runCatching { orig.delete() }
                        }
                    }
                }
                uiMessage.emit("已加入持久化调度队列（待确认）：离开聊天页与重启均保留，确认后才会执行扣费")
            } catch (cancel: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) {
                    cleanupUnreferencedScheduledBatch(batchId)
                }
                throw cancel
            } catch (e: Exception) {
                val cleanupDecision = withContext(NonCancellable + Dispatchers.IO) {
                    cleanupUnreferencedScheduledBatch(batchId)
                }
                localError.value = when (cleanupDecision) {
                    com.example.dalyoko.harness.BatchCleanupDecision.KEPT_REFERENCED ->
                        "任务已写入队列但后续步骤中断，任务与附件已保留在持久任务中心：${e.message?.take(120) ?: "请核对确认"}"
                    com.example.dalyoko.harness.BatchCleanupDecision.KEPT_UNKNOWN ->
                        "加入持久队列中断且暂时无法确认附件引用状态，已保留附件文件未删除，请查看任务中心核对：${e.message?.take(120) ?: "未知错误"}"
                    com.example.dalyoko.harness.BatchCleanupDecision.DELETED_UNREFERENCED ->
                        "加入持久队列失败（草稿与附件已保留）：${e.message?.take(160) ?: "未知错误"}"
                }
            } finally {
                persistentScheduleEnqueueInProgress.set(false)
            }
        }
    }

    fun confirmScheduledTask(taskId: String) { viewModelScope.launch(Dispatchers.IO) { container.persistentTaskScheduler.confirmAndRun(taskId) } }
    fun rebindScheduledTask(taskId: String) { viewModelScope.launch(Dispatchers.IO) { container.rebindScheduledTaskSnapshot(taskId) } }
    fun stopScheduledTask(taskId: String) { viewModelScope.launch(Dispatchers.IO) { container.persistentTaskScheduler.stopTask(taskId) } }
    fun deleteScheduledTask(taskId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            container.deleteScheduledTaskWithFiles(taskId)
        }
    }

    override fun onCleared() {
        prewarmJob?.cancel()
        flushDraftToDisk()
        super.onCleared()
    }

    companion object {
        fun factory(container: AppContainer, id: String, fresh: Boolean) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(container, id, fresh) as T
        }
    }
}

internal class ComposerTrackedStateFlow<T>(
    private val backing: MutableStateFlow<T>,
    private val onSet: () -> Unit,
) : MutableStateFlow<T> by backing {
    override var value: T
        get() = backing.value
        set(v) {
            onSet()
            backing.value = v
        }

    override fun compareAndSet(expect: T, update: T): Boolean {
        val ok = backing.compareAndSet(expect, update)
        if (ok) onSet()
        return ok
    }

    override suspend fun emit(value: T) {
        onSet()
        backing.emit(value)
    }

    override fun tryEmit(value: T): Boolean {
        onSet()
        return backing.tryEmit(value)
    }
}
