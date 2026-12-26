package com.example.dalyoko.ui.chat

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.room.withTransaction
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.local.*
import com.example.dalyoko.harness.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class SendReviewState(val plan: TurnPlan, val snapshot: SendSnapshotEntity)

class ChatViewModel(private val container: AppContainer, private val id: String, private val fresh: Boolean) : ViewModel() {
    private val repo = container.repository
    private val coordinator = container.taskCoordinator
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
    private var prewarmInFlightKey: Triple<String, String, String>? = null
    private var prewarmDoneKey: Triple<String, String, String>? = null
    private var prewarmedSummary: String? = null

    private data class PrewarmSignal(
        val ratio: Float,
        val enabled: Boolean,
        val running: Boolean,
        val compacting: Boolean,
        val profileId: String,
    )
    val localError = MutableStateFlow<String?>(null)
    val draft = MutableStateFlow("")
    val staged = MutableStateFlow<List<AttachmentEntity>>(emptyList())
    val hasKey = MutableStateFlow(container.apiKeyStore.hasKey() || demoMode.value)
    val taskMode = MutableStateFlow(coordinator.tasks.value[id]?.taskMode ?: false)
    val thinking = MutableStateFlow("auto")
    val review = MutableStateFlow<SendReviewState?>(null)
    private val _queued = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queued: StateFlow<List<QueuedMessage>> = _queued.asStateFlow()
    private val sendMutex = Mutex()
    private val draining = AtomicBoolean(false)
    private var reviewQueueId: String? = null
    private var submitted: String? = null
    private var clearOnSave = false
    private var created = !fresh

    init {
        refreshSkills()
        viewModelScope.launch {
            permissionMode.collect { mode ->
                taskMode.value = mode != AgentPermissionMode.CHAT
            }
        }
        viewModelScope.launch {
            demoMode.collect { hasKey.value = container.apiKeyStore.hasKey(activeProfile.value.id) || it }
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
            }.combine(path) { signal, branchPath -> signal to branchPath }.collect { (signal, branchPath) ->
                maybeStartPrewarm(signal, branchPath)
            }
        }
        viewModelScope.launch {
            coordinator.tasks.map { it[id] }.collect { state ->
                if (state == null || submitted != state.runId) return@collect
                if (state.saved) {
                    created = true
                    if (clearOnSave) { draft.value = ""; staged.value = emptyList() }
                    clearOnSave = false
                }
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
    }
    fun refreshKey() { hasKey.value = container.apiKeyStore.hasKey(activeProfile.value.id) || demoMode.value }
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
        val key = Triple(expectedLeaf, model, signal.profileId)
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
                            userPrompt = ContextCompactor.buildUserPrompt(ContextCompactor.buildTranscript(branchPath)),
                            model = model,
                            thinking = "off",
                            providerProfileId = signal.profileId,
                            budgetKind = com.example.dalyoko.data.budget.AttemptKinds.PREWARM,
                            budgetPoolKey = "conv:$id",
                            budgetConversationId = id,
                        )
                    }
                }
                val currentLeaf = withContext(Dispatchers.IO) { repo.getConversation(id)?.currentLeafId }
                if (currentLeaf == expectedLeaf && summary.isNotBlank()) {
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
    fun refreshSkills() {
        viewModelScope.launch {
            skills.value = withContext(Dispatchers.IO) {
                runCatching { WorkspaceSkills().listSkills() }.getOrDefault(emptyList())
            }
        }
    }
    fun runSkillCommand(name: String, args: String = "") {
        if (busy.value || coordinator.busy(id)) return
        viewModelScope.launch {
            try {
                val body = withContext(Dispatchers.IO) { WorkspaceSkills().loadSkillBody(name) }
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
    fun prepare(edit: MessageEntity? = null, edited: String = "", retry: MessageEntity? = null) = operate {
        require(!compacting.value) { "正在压缩上下文，请稍候" }
        val demo = demoMode.value || container.settingsStore.demoModeEnabled.first()
        hasKey.value = container.apiKeyStore.hasKey(activeProfile.value.id) || demo
        require(hasKey.value) { "请先到设置中为当前服务商保存 API key" }
        val content = if (edit == null) draft.value else edited
        val plan = withContext(Dispatchers.IO) {
            container.recovered.await()
            val chat = repo.getConversation(id)
            require(!created || chat != null) { "会话已删除" }
            val allRows = repo.getAllMessages(id)
            val files = container.database.attachmentDao().getByConversation(id)
            val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: activeProfile.value.defaultModel
            planTurn(id, chat, allRows, files, content,
                if (edit == null && retry == null) staged.value else emptyList(), model,
                thinking.value, permissionMode.value != AgentPermissionMode.CHAT,
                edit?.id, retry?.id, permissionMode.value,
                providerProfileId = activeProfile.value.id)
        }
        val snap = withContext(Dispatchers.IO) { snapshotManager.createFromPlan(plan) }
        clearOnSave = edit == null && retry == null
        reviewQueueId = null
        review.value = SendReviewState(plan.copy(sendSnapshotId = snap.id), snap)
    }

    fun dismissReview() {
        val queueId = reviewQueueId
        review.value = null
        reviewQueueId = null
        if (queueId != null) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { snapshotManager.requeue(queueId) }
            }
        }
    }

    fun submit(plan: TurnPlan) {
        viewModelScope.launch {
            try {
                val snapId = plan.sendSnapshotId
                val fromQueue = reviewQueueId != null
                if (snapId != null && fromQueue && coordinator.busy(id)) {
                    withContext(Dispatchers.IO) {
                        coordinator.stop(id)
                        if (!awaitNotBusy()) throw IllegalStateException("正在停止当前任务，请稍后再试")
                    }
                }
                val execPlan: TurnPlan = if (snapId != null) {
                    withContext(Dispatchers.IO) {
                        if (fromQueue) {
                            snapshotManager.updateFromPlan(snapId, plan, clearPreviousRun = true)
                        } else {
                            snapshotManager.updateFromPlan(snapId, plan)
                        }
                        val admit = snapshotManager.admit(snapId)
                        if (!admit.ok) throw IllegalStateException(admit.reason ?: "发送前复核未通过")
                        if (fromQueue) {
                            snapshotManager.buildPlanForSnapshot(container.database.sendSnapshotDao().get(snapId)!!)
                        } else plan.copy(sendSnapshotId = snapId)
                    }
                } else plan
                val started = withContext(Dispatchers.IO) {
                    if (coordinator.busy(id)) false else coordinator.start(execPlan)
                }
                if (started) {
                    review.value = null
                    reviewQueueId = null
                    submitted = coordinator.tasks.value[id]?.runId
                    if (snapId == null) clearOnSave = false
                    if (snapId != null) {
                        withContext(Dispatchers.IO) { snapshotManager.dequeueOnly(snapId) }
                        scheduleQueueCleanup(snapId, execPlan)
                    }
                } else {
                    localError.value = "本次无法发送，请检查内容长度或正在运行的任务。"
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                review.value = null
                reviewQueueId = null
                localError.value = e.message?.take(280) ?: "发送失败，请重试"
            }
        }
    }

    fun loadModels() = operate {
        if (demoMode.value) return@operate
        val profile = activeProfile.value
        val key = withContext(Dispatchers.IO) { container.apiKeyStore.load(profile.id) }
        if (!key.isNullOrBlank()) {
            models.value = withContext(Dispatchers.IO) { container.listModelsFor(profile, key) }
        }
    }
    fun chooseModel(model: String) = operate {
        repo.updateConversationModel(id, model)
        container.settingsStore.setDefaultModel(model)
    }
    fun select(target: String) = operate {
        val row = repo.getMessage(target)
        require(row?.conversationId == id && row.role != MessageRoles.TOOL && row.toolCallsJson == null) { "请选择完整的问题或回答" }
        repo.updateCurrentLeaf(id, target)
        snapshotManager.pauseQueuedForConversation(id, "已手动切换分支，队列已暂停")
    }
    fun rename(title: String) = operate { if (title.isNotBlank()) repo.updateConversationTitle(id, title.trim()) }
    fun delete(onDeleted: () -> Unit) = operate {
        repo.deleteConversation(id)
        onDeleted()
    }
    fun revoke() = operate { container.database.approvalDao().revokeNetwork(id) }

    fun enqueueDraft() {
        val text = draft.value
        val files = staged.value
        if (text.isBlank() && files.isEmpty()) return
        val dirId = UUID.randomUUID().toString()
        val model = conversation.value?.modelId?.takeIf { it.isNotBlank() } ?: activeProfile.value.defaultModel
        val th = thinking.value
        val mode = permissionMode.value
        draft.value = ""
        staged.value = emptyList()
        clearOnSave = false
        viewModelScope.launch {
            try {
                val copied = withContext(Dispatchers.IO) { copyForQueue(dirId, files) }
                withContext(Dispatchers.IO) {
                    val runs = container.database.agentRunDao().observeAll().first()
                        .filter { it.conversationId == id }
                    val prevRunId = runs.maxByOrNull { it.startedAt }?.id
                    val leaf = repo.getConversation(id)?.currentLeafId
                    snapshotManager.createQueuedSnapshot(
                        conversationId = id,
                        draftText = text,
                        draftAttachments = copied,
                        model = model,
                        thinking = th,
                        permissionMode = mode,
                        profileId = activeProfile.value.id,
                        previousRunId = prevRunId,
                        expectedLeaf = leaf,
                    )
                }
                if (!coordinator.busy(id)) triggerDrain()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                withContext(NonCancellable + Dispatchers.IO) { deleteQueueDir(dirId) }
                if (draft.value.isBlank()) draft.value = text
                if (staged.value.isEmpty()) staged.value = files
                localError.value = e.message?.take(280) ?: "加入队列失败"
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

    fun sendQueuedNow(id: String) {
        if (review.value != null) return
        viewModelScope.launch {
            try {
                val plan = withContext(Dispatchers.IO) {
                    val snap = container.database.sendSnapshotDao().get(id) ?: return@withContext null
                    if (coordinator.busy(id)) {
                        coordinator.stop(id)
                        if (!awaitNotBusy()) throw IllegalStateException("正在停止当前任务，请稍后再试")
                    }
                    snapshotManager.buildPlanForSnapshot(snap).copy(sendSnapshotId = snap.id)
                } ?: return@launch
                reviewQueueId = id
                review.value = SendReviewState(plan, container.database.sendSnapshotDao().get(id)!!)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                localError.value = e.message?.take(280) ?: "无法打开发送确认"
            }
        }
    }

    /** Mid-turn steer: inject into the running turn without aborting the overall task (Codex TurnInputMode.Steer). */
    fun steerDraft() {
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
        if (coordinator.steer(id, text)) {
            draft.value = ""
            viewModelScope.launch { uiMessage.emit("插话已提交：将在当前回合下一次模型调用前注入，不中断任务") }
        } else {
            // Turn already finishing; fall back to the next-turn queue so nothing is lost.
            enqueueDraft()
            viewModelScope.launch { uiMessage.emit("当前回合即将结束，插话已转入队列自动续发") }
        }
    }

    fun interruptAndSendDraft() {
        if (!coordinator.busy(id)) {
            prepare()
            return
        }
        val text = draft.value
        val files = staged.value
        if (text.isBlank() && files.isEmpty()) return
        draft.value = ""
        staged.value = emptyList()
        clearOnSave = false
        viewModelScope.launch {
            sendMutex.withLock {
                try {
                    coordinator.stop(id)
                    if (!awaitNotBusy()) {
                        localError.value = "正在停止当前任务，请稍后再试。"
                        return@withLock
                    }
                    val demo = demoMode.value || container.settingsStore.demoModeEnabled.first()
                    hasKey.value = container.apiKeyStore.hasKey(activeProfile.value.id) || demo
                    require(hasKey.value) { "请先到设置中为当前服务商保存 API key" }
                    val plan = withContext(Dispatchers.IO) {
                        container.recovered.await()
                        val chat = repo.getConversation(id)
                        require(!created || chat != null) { "会话已删除" }
                        val allRows = repo.getAllMessages(id)
                        val allFiles = container.database.attachmentDao().getByConversation(id)
                        val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: activeProfile.value.defaultModel
                        planTurn(id, chat, allRows, allFiles, text, files, model, thinking.value,
                            permissionMode.value != AgentPermissionMode.CHAT,
                            permissionMode = permissionMode.value, providerProfileId = activeProfile.value.id)
                    }
                    val snap = withContext(Dispatchers.IO) { snapshotManager.createFromPlan(plan) }
                    reviewQueueId = null
                    review.value = SendReviewState(plan.copy(sendSnapshotId = snap.id), snap)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    if (draft.value.isBlank()) draft.value = text
                    if (staged.value.isEmpty()) staged.value = files
                    localError.value = e.message?.take(280) ?: "打断发送失败"
                }
            }
        }
    }


    fun setPermissionMode(mode: AgentPermissionMode) {
        viewModelScope.launch {
            taskMode.value = mode != AgentPermissionMode.CHAT
            container.settingsStore.setPermissionMode(mode)
            uiMessage.emit("模式已切换为「${unifiedModeTitle(mode)}」")
        }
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
                val transcript = ContextCompactor.buildTranscript(branchPath)
                val model = chat?.modelId?.takeIf { it.isNotBlank() } ?: defaultModel.value
                val profileId = activeProfile.value.id
                val cacheKey = expectedLeaf?.let { Triple(it, model, profileId) }
                val cached = if (focus.isBlank() && cacheKey != null && prewarmDoneKey == cacheKey) {
                    prewarmedSummary
                } else null
                prewarmedSummary = null
                prewarmDoneKey = null
                val summary = cached ?: withContext(Dispatchers.IO) {
                    withTimeout(180_000L) {
                        coordinator.completeOnce(
                            systemPrompt = ContextCompactor.SYSTEM_PROMPT,
                            userPrompt = ContextCompactor.buildUserPrompt(transcript, focus),
                            model = model,
                            thinking = "off",
                            providerProfileId = profileId,
                            budgetKind = com.example.dalyoko.data.budget.AttemptKinds.SUMMARY,
                            budgetPoolKey = "conv:$id",
                            budgetConversationId = id,
                        )
                    }
                }
                val nowMs = System.currentTimeMillis()
                val recentUsers = ContextCompactor.selectRecentUserContents(branchPath)
                val rootUser = MessageEntity(
                    id = UUID.randomUUID().toString(),
                    conversationId = id,
                    parentId = null,
                    role = MessageRoles.USER,
                    content = ContextCompactor.checkpointUserContent(summary, branchPath.size, expectedLeaf, recentUsers),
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
                    container.database.withTransaction {
                        val current = repo.getConversation(id)
                        require(current?.currentLeafId == expectedLeaf) { "压缩期间分支已变化，未写入检查点，请重试" }
                        container.database.messageDao().insertAll(listOf(rootUser, ack))
                        container.database.conversationDao().updateLeaf(id, ack.id, nowMs + 1)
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
        if (!draining.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                sendMutex.withLock { attemptQueueHead() }
            } finally {
                draining.set(false)
            }
        }
    }

    private suspend fun attemptQueueHead() {
        try {
            if (coordinator.busy(id) && !awaitNotBusy()) return
            if (review.value != null) return
            val nextQ = withContext(Dispatchers.IO) {
                container.database.queuedSendDao().getByConversation(id).firstOrNull()
            } ?: return
            val snap = withContext(Dispatchers.IO) {
                container.database.sendSnapshotDao().get(nextQ.snapshotId)
            } ?: return
            if (snap.status != SendSnapshotStatuses.QUEUED) return
            val admit = withContext(Dispatchers.IO) { snapshotManager.admit(snap.id) }
            if (!admit.ok) {
                localError.value = admit.reason
                return
            }
            val plan = withContext(Dispatchers.IO) {
                snapshotManager.buildPlanForSnapshot(
                    container.database.sendSnapshotDao().get(snap.id)!!
                )
            }
            val started = withContext(Dispatchers.IO) { coordinator.start(plan) }
            if (started) {
                withContext(Dispatchers.IO) { snapshotManager.dequeueOnly(snap.id) }
                submitted = coordinator.tasks.value[id]?.runId
                clearOnSave = false
                scheduleQueueCleanup(snap.id, plan)
            } else {
                withContext(Dispatchers.IO) {
                    snapshotManager.markPaused(snap.id, "自动续发冲突或内容过长，请手动确认发送")
                }
                localError.value = "队列消息无法自动发送，已暂停等待手动确认。"
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            localError.value = e.message?.take(280) ?: "队列消息发送失败"
        }
    }

    private fun scheduleQueueCleanup(snapshotId: String, plan: TurnPlan) {
        val dirs = plan.files.mapNotNull { a ->
            a.localPath?.let { File(it).canonicalFile.parentFile }
        }.distinct().filter { it.parentFile?.name == "queued-drafts" }
        if (dirs.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val runId = coordinator.tasks.value[id]?.runId
            for (i in 0 until 100) {
                val st = coordinator.tasks.value[id]
                if (st != null && st.runId == runId && (st.saved || !st.running)) break
                delay(200)
            }
            dirs.forEach { runCatching { it.deleteRecursively() } }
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

    override fun onCleared() {
        prewarmJob?.cancel()
        super.onCleared()
    }

    companion object {
        fun factory(container: AppContainer, id: String, fresh: Boolean) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(container, id, fresh) as T
        }
    }
}
