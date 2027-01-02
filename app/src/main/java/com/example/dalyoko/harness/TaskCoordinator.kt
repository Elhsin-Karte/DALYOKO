package com.example.dalyoko.harness

import androidx.room.withTransaction
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.AnthropicApi
import com.example.dalyoko.data.AnthropicModelProvider
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.DeepSeekApi
import com.example.dalyoko.data.DeepSeekModelProvider
import com.example.dalyoko.data.ProviderProfile
import com.example.dalyoko.data.ProviderType
import com.example.dalyoko.data.WireDialect
import com.example.dalyoko.data.local.*
import com.example.dalyoko.data.redactSecrets
import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal var afterAdmitForExecutionBeforeCommitHookForTest: (suspend () -> Unit)? = null
internal var afterToolMessageBeforeMetaHookForTest: (suspend () -> Unit)? = null

interface SessionBackend {
    val tasks: StateFlow<Map<String, TaskState>>
    val pendingApprovals: StateFlow<List<TaskApproval>>
    fun start(plan: TurnPlan): Boolean
    fun stop(conversationId: String)
    fun steer(conversationId: String, text: String): Boolean
    fun resolveApproval(approvalId: String, decision: ApprovalDecision)
}

data class TaskApproval(
    val id: String, val conversationId: String, val runId: String, val messageId: String,
    val call: ToolCall, val spec: ToolSpec, val site: String?, val overwrites: Boolean,
    val exitPlanContent: String? = null, val permissionRevision: Long? = null,
    internal val decision: CompletableDeferred<ApprovalDecision> = CompletableDeferred(),
    internal val questionAnswers: CompletableDeferred<String> = CompletableDeferred(),
    val policyRevisionAtPrompt: Long = -1L,
    val workspaceKeyAtPrompt: String? = null,
    val offlineDemo: Boolean = false,
    val customWorkspaceRoot: String? = null,
)

data class TaskState(
    val conversationId: String, val runId: String, val taskMode: Boolean, val running: Boolean = true,
    val streamingContent: String = "", val streamingReasoning: String = "", val error: String? = null,
    val outcome: String? = null, val step: String = "准备消息", val saved: Boolean = false,
)

/** One job per conversation. Screens observe it, but never own or replay it. */
class TaskCoordinator(
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val provider: (String, TurnPlan) -> ModelProvider = { key, plan ->
        if (plan.expectedDemoMode ?: container.isDemoModeActive()) {
            DemoChatModelProvider()
        } else {
            val profile = container.profileForIdOrNull(plan.providerProfileId)
                ?: throw IllegalStateException("所选服务商配置不存在，已阻止发送")
            container.buildModelProvider(profile, key, plan.actualModel, plan.thinking)
        }
    },
    private val loadKey: () -> String? = { container.apiKeyStore.load() },
    private val tools: () -> List<Tool> = { ToolCatalog.tools },
    private val loadKeyForProfile: ((String) -> String?)? = null,
    private val profileProvider: ((String) -> ProviderProfile?)? = null,
    private val agentHooks: () -> List<AgentHook> = { emptyList() },
) : SessionBackend {
    private val db = container.database
    private val repo = container.repository
    private val state = MutableStateFlow<Map<String, TaskState>>(emptyMap())
    override val tasks = state.asStateFlow()
    private val pending = MutableStateFlow<List<TaskApproval>>(emptyList())
    override val pendingApprovals = pending.asStateFlow()
    private val deferredApprovals = MutableStateFlow<Set<String>>(emptySet())
    val deferredApprovalIds: StateFlow<Set<String>> = deferredApprovals.asStateFlow()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val jobByRunId = ConcurrentHashMap<String, Job>()
    private val askDenialFeedback = ConcurrentHashMap<String, String>()
    private val steerInboxes = ConcurrentHashMap<String, SteerInbox>()
    fun busy(id: String) = jobs.containsKey(id)
    private companion object {
        const val STREAM_UI_EMIT_INTERVAL_MS = 100L
    }
    private fun update(id: String, transform: (TaskState) -> TaskState) {
        state.update { map -> map[id]?.let { map + (id to transform(it)) } ?: map }
    }
    fun clearError(id: String) = update(id) { it.copy(error = null) }
    override fun stop(conversationId: String) { jobs[conversationId]?.cancel() }

    override fun steer(conversationId: String, text: String): Boolean {
        val inbox = steerInboxes[conversationId] ?: return false
        if (!inbox.offer(text)) return false
        pending.value
            .filter { it.conversationId == conversationId && !it.decision.isCompleted }
            .forEach { prompt ->
                prompt.decision.complete(ApprovalDecision.DENY)
            }
        return true
    }

    fun hasPendingApproval(conversationId: String): Boolean =
        pending.value.any { it.conversationId == conversationId && !it.decision.isCompleted }

    private fun removePendingPrompt(promptId: String) {
        deferredApprovals.update { it - promptId }
        pending.update { list -> list.filterNot { it.id == promptId } }
    }

    fun deferApproval(approvalId: String) {
        val prompt = pending.value.firstOrNull { it.id == approvalId }
        if (prompt != null && !prompt.decision.isCompleted) deferredApprovals.update { it + approvalId }
    }

    fun reopenApproval(approvalId: String) {
        deferredApprovals.update { it - approvalId }
    }

    override fun resolveApproval(approvalId: String, decision: ApprovalDecision) {
        deferredApprovals.update { it - approvalId }
        pending.value.firstOrNull { it.id == approvalId }?.decision?.complete(decision)
    }

    fun resolveQuestionAnswers(approvalId: String, answersJson: String) {
        deferredApprovals.update { it - approvalId }
        pending.value.firstOrNull { it.id == approvalId }?.let { prompt ->
            prompt.questionAnswers.complete(answersJson)
            prompt.decision.complete(ApprovalDecision.ALLOW_ONCE)
        }
    }

    override fun start(plan: TurnPlan): Boolean = startWithRunId(plan) != null

    fun startTracked(plan: TurnPlan): String? = startWithRunId(plan)

    /** Starts job and returns its exact unique runId, or null when rejected (busy / tooLarge / demo env mismatch). */
    fun startWithRunId(plan: TurnPlan): String? {
        if (plan.tooLarge) return null
        // Bug 23: synchronous execution-environment guard before registering or launching anything.
        if (plan.expectedDemoMode != null && plan.expectedDemoMode != container.isDemoModeActive()) return null
        val id = plan.conversationId
        val run = newId()
        val inbox = SteerInbox()
        val job = scope.launch(start = CoroutineStart.LAZY) { execute(plan, run, inbox) }
        val registered = synchronized(jobs) {
            if (jobs.containsKey(id)) false else {
                jobs[id] = job
                jobByRunId[run] = job
                true
            }
        }
        if (!registered) { job.cancel(); return null }
        steerInboxes[id] = inbox
        state.update { it + (id to TaskState(id, run, plan.taskMode)) }
        job.invokeOnCompletion {
            // Remove job handles BEFORE publishing pending/running=false Flow updates so observers of
            // running=false or empty pendingApprovals never see stale busy(id)=true (happens-before via StateFlow volatile write).
            synchronized(jobs) {
                jobs.remove(id, job)
                jobByRunId.remove(run, job)
            }
            steerInboxes.remove(id, inbox)
            inbox.close()
            val removedIds = pending.value.filter { it.runId == run }.mapTo(HashSet()) { it.id }
            deferredApprovals.update { it - removedIds }
            pending.update { list -> list.filterNot { it.runId == run } }
            update(id) { cur -> if (cur.runId == run) cur.copy(running = false, streamingContent = "", streamingReasoning = "") else cur }
        }
        return if (job.start()) run else {
            synchronized(jobs) {
                jobs.remove(id, job)
                jobByRunId.remove(run, job)
            }
            null
        }
    }

    /** Bug 29: cancel only when the conversation's current job IS the job for this exact runId (atomic under lock). */
    fun stopIfCurrent(conversationId: String, runId: String): Boolean {
        val target = synchronized(jobs) {
            val current = jobs[conversationId] ?: return false
            val mapped = jobByRunId[runId] ?: return false
            if (current !== mapped) return false
            current
        }
        target.cancel()
        return true
    }

    /** Suspends on the exact Job handle (no busy polling); immune to later runs on same conversation. */
    suspend fun awaitRun(runId: String, timeoutMs: Long): Boolean {
        val job = jobByRunId[runId] ?: return true
        return withTimeoutOrNull(timeoutMs) { job.join(); true } ?: false
    }

    private fun outputRelativePathForCall(call: ToolCall): String? {
        val args = ToolArguments.parseObject(call.argumentsJson)
        val raw = args.string("path")?.trim().orEmpty()
        if (raw.isEmpty()) return null
        if (call.name == FileExportTool.TOOL_NAME) {
            val format = (args.string("format") ?: "").trim()
            return FileExportTool.normalizedOutputPath(format, raw)
        }
        return raw
    }

    private fun isWritePathWithinAllowlist(call: ToolCall, ws: WorkspaceFiles, allow: Set<String>): Boolean =
        runCatching {
            val outPath = outputRelativePathForCall(call) ?: return@runCatching false
            val canonical = ws.canonicalRelativePath(outPath)
            canonical in allow
        }.getOrDefault(false)

    private suspend fun step(id: String, run: String, kind: String, title: String, detail: String = "") {
        db.agentRunDao().addStep(RunStepEntity(newId(), run, kind, title, detail.take(400), now()))
        update(id) { it.copy(step = title) }
    }

    // Look up the full branch before history trimming. A trial can reference a root
    // in its source conversation, so use the root's identity, not the active UI tab.
    private suspend fun checkpointToolNames(plan: TurnPlan): Set<String>? {
        val root = plan.path.firstOrNull() ?: return null
        val meta = db.contextCheckpointMetaDao().getByRootMessageId(root.id) ?: return null
        if (meta.conversationId != root.conversationId) return emptySet()
        if (meta.selectedToolGroupsJson.trim() == ContextToolGroups.UNRESTRICTED_SENTINEL_JSON) return null
        return when (val parsed = ScheduledTaskPayloadCodec.parseToolScope(meta.selectedToolGroupsJson)) {
            is ToolScope.Restricted -> parsed.names
            // Unlike scheduled task payloads, an empty checkpoint selection means no tools.
            ToolScope.Unrestricted, is ToolScope.Invalid -> emptySet()
        }
    }

    private suspend fun execute(original: TurnPlan, run: String, steerInbox: SteerInbox) {
        val id = original.conversationId
        var status = RunStatuses.FAILED
        var error: String? = null
        var saved = false
        var partial: MessageEntity? = null
        var lastSave = 0L
        var lastDeltaUiEmitMs = 0L
        val text = StringBuilder()
        val thinking = StringBuilder()
        var modelRequestsStarted = 0
        var lastModelRequestCompleted = false
        var committedFileOpsCount = 0
        val browserLeafBefore = if (original.preserveBrowserLeaf) db.conversationDao().get(id)?.currentLeafId else null
        val backgroundWrittenIds = HashSet<String>()
        suspend fun persistRunMessage(row: MessageEntity) {
            if (original.preserveBrowserLeaf) {
                // Background runs write onto their own branch chain without ever moving the user's browsing leaf.
                db.messageDao().insert(row)
                backgroundWrittenIds.add(row.id)
            } else {
                repo.appendMessage(row)
            }
        }
        try {
            container.recovered.await()
            // Bug 23 TOCTOU re-check: never execute if environment changed between start and execution coroutine.
            if (original.expectedDemoMode != null && original.expectedDemoMode != container.isDemoModeActive()) {
                throw IllegalStateException("离线演示运行环境已切换，已拒绝执行，请重新确认运行环境后再发送")
            }
            val initialSnap = container.settingsStore.policySnapshot()
            val initialDemo = original.expectedDemoMode ?: container.isDemoModeActive()
            val startMode = ExecutionPolicy.capMode(
                ExecutionPolicy.resolveEffectiveMode(original.permissionMode, original.taskMode),
                original.permissionCeiling,
            )
            val checkpointScope = checkpointToolNames(original)
            val normalized = original.copy(
                taskMode = startMode != AgentPermissionMode.CHAT,
                permissionMode = startMode,
                expectedDemoMode = initialDemo,
                toolWhitelist = when {
                    checkpointScope == null -> original.toolWhitelist
                    original.toolWhitelist == null -> checkpointScope
                    else -> original.toolWhitelist.intersect(checkpointScope)
                },
            )
            if (normalized.sendSnapshotId != null) {
                container.sendSnapshotManager.admitForExecution(normalized.sendSnapshotId, normalized)
            }
            val profileId = normalized.providerProfileId
            val profile = container.profileForIdOrNull(profileId)
                ?: throw IllegalStateException("所选服务商配置不存在或已删除，已阻止发送")
            if (!initialDemo && profile.type != ProviderType.DEEPSEEK && normalized.selectedFiles.any { !it.isImage }) {
                throw IllegalArgumentException("当前服务商仅支持图片附件，请移除文档附件或切换到 DeepSeek")
            }
            val key = resolveKey(profileId, isOneShot = false, allowDemoFallback = initialDemo)
            val attachmentPoolKey = normalized.budgetPoolKey ?: "run:$run"
            val frozenSnapBudget = normalized.sendSnapshotId?.let { sid -> runCatching { db.sendSnapshotDao().get(sid) }.getOrNull() }?.budgetLimitMicros
            if (!initialDemo && normalized.selectedFiles.isNotEmpty()) {
                container.budgetGate.precheckUnboundedAttachments(
                    poolKey = attachmentPoolKey,
                    count = normalized.selectedFiles.size,
                    label = "本次发送的 ${normalized.selectedFiles.size} 个文档/图片附件",
                    poolLimitMicros = frozenSnapBudget,
                )
            }
            val plan = commit(normalized, run, policyRevision = initialSnap.revision)
            saved = true
            // Fail-closed sandbox binding: when customWorkspaceRoot is specified, never fall back to app/demo workspace.
            val customWs: WorkspaceFiles? = original.customWorkspaceRoot?.let { rawRoot -> openRequiredCustomWorkspace(rawRoot) }
            if (plan.sendSnapshotId != null) {
                container.sendSnapshotManager.markConsumed(plan.sendSnapshotId)
            }
            update(id) { it.copy(saved = true) }
            step(id, run, "START", if (plan.taskMode) "开始执行任务" else "开始聊天", "${plan.actualModel} · ${plan.selected.size} 条消息")
            if (!initialDemo && plan.selectedFiles.isNotEmpty()) {
                step(
                    id, run, "BUDGET", "附件费用风险提示",
                    "本次包含 ${plan.selectedFiles.size} 个文档/图片附件；服务端解析后的实际 Token 与费用可能超出本地预估，请留意任务账本。",
                )
            }
            val remoteScope = RemoteFileScopeRegistry(container.context)
            val localShaById: Map<String, String> = if (initialDemo) emptyMap() else withContext(Dispatchers.IO) {
                val m = HashMap<String, String>()
                for (f in plan.selectedFiles) {
                    val lp = f.localPath ?: continue
                    val file = java.io.File(lp)
                    if (!file.isFile) continue
                    val digest = runCatching {
                        val md = java.security.MessageDigest.getInstance("SHA-256")
                        file.inputStream().use { ins ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                if (n > 0) md.update(buf, 0, n)
                            }
                        }
                        md.digest().joinToString("") { b -> "%02x".format(b) }
                    }.getOrNull()
                    if (digest != null) m[f.id] = digest
                }
                m
            }
            val uploadBudgetMeta = com.example.dalyoko.data.budget.AttemptMeta(
                poolKey = attachmentPoolKey, runId = run, conversationId = id,
                kind = com.example.dalyoko.data.budget.AttemptKinds.MAIN,
                providerProfileId = profileId, providerLabel = profile.label, providerType = profile.type.name,
                poolLimitMicros = frozenSnapBudget,
            )
            val toolErrorByMessageId: Map<String, Boolean> = runCatching {
                val map = HashMap<String, Boolean>()
                val msgById = db.messageDao().getByConversation(id).associateBy { it.id }
                for (stepRow in db.agentRunDao().getStepsByKindForConversation(id, "TOOL_RESULT_META")) {
                    val obj = runCatching { org.json.JSONObject(stepRow.detail) }.getOrNull() ?: continue
                    if (obj.optInt("v", -1) != 1) continue
                    val mid = obj.optString("messageId", "").takeIf { it.isNotBlank() } ?: continue
                    val msg = msgById[mid] ?: continue
                    val expectedTcId = msg.toolCallId ?: ""
                    if (msg.role != MessageRoles.TOOL || msg.runId != stepRow.runId || obj.optString("runId", "") != stepRow.runId || expectedTcId.isBlank() || obj.optString("toolCallId", "") != expectedTcId) continue
                    if (obj.has("isError")) map[mid] = obj.optBoolean("isError", true)
                }
                map
            }.getOrDefault(emptyMap())
            val request = withContext(com.example.dalyoko.data.budget.AttemptContextElement(uploadBudgetMeta)) {
                plan.toRequestMessages(
                    canReuseRemoteFileId = { att ->
                        val r = att.remoteFileId
                        val sha = localShaById[att.id]
                        !initialDemo && r != null && sha != null && remoteScope.canReuse(r, profileId, key, sha)
                    },
                    upload = { attachment, file ->
                        if (initialDemo) {
                            "demo-offline-file-${attachment.id}"
                        } else {
                            require(profileId == DEEPSEEK_PROFILE_ID) { "当前服务商不支持文档上传，请切换到 DeepSeek" }
                            step(id, run, "UPLOAD", "上传文档", attachment.fileName)
                            container.deepSeekApi.uploadDocument(key, file, attachment.fileName).also { uploadedId ->
                                db.attachmentDao().update(attachment.copy(remoteFileId = uploadedId))
                                remoteScope.record(uploadedId, profileId, key, localShaById[attachment.id])
                            }
                        }
                    },
                    toolErrorByMessageId = toolErrorByMessageId,
                )
            }
            val livePolicy = AtomicReference(
                ExecutionPolicy(
                    requestedMode = plan.permissionMode,
                    taskMode = plan.taskMode,
                    disabledTools = initialSnap.disabledTools,
                    subagentEnabled = initialSnap.subagentEnabled,
                    workspaceKey = workspaceKeyOf(initialSnap),
                    revision = initialSnap.revision,
                    offlineDemo = initialDemo,
                    permissionCeiling = normalized.permissionCeiling,
                    approvalProfileStorageKey = initialSnap.approvalProfile,
                ),
            )
            val lastSettingsMode = AtomicReference(initialSnap.mode)
            val askTool = AskUserQuestionTool()
            val approvedWriteHashes = ApprovedWriteHashRegistry()
            val rawTools = tools()
            val toolSource = if (initialDemo && rawTools.none { it.spec.name == DemoShowcaseTool.TOOL_NAME }) {
                rawTools + DemoShowcaseTool
            } else rawTools
            val workspaceSkills = WorkspaceSkills {
                customWs ?: if (initialDemo) WorkspaceFiles.demoWorkspace() else WorkspaceFiles.appWorkspace()
            }
            val baseTools = toolSource.filterNot { it.spec.name == "demo_echo" }.map { tool ->
                if (!initialDemo && customWs == null) tool else when (tool.spec.name) {
                    "files_list" -> FileListTool { customWs ?: WorkspaceFiles.demoWorkspace() }
                    "files_read" -> FileReadTool { customWs ?: WorkspaceFiles.demoWorkspace() }
                    "files_glob" -> FileGlobTool { customWs ?: WorkspaceFiles.demoWorkspace() }
                    "files_grep" -> FileGrepTool { customWs ?: WorkspaceFiles.demoWorkspace() }
                    "files_read_range" -> FileReadRangeTool { customWs ?: WorkspaceFiles.demoWorkspace() }
                    "files_write" -> FileWriteTool { customWs ?: WorkspaceFiles.demoWorkspace() }
                    FileEditTool.TOOL_NAME -> FileEditTool { customWs ?: WorkspaceFiles.demoWorkspace() }
                    FileExportTool.TOOL_NAME -> FileExportTool { customWs ?: WorkspaceFiles.demoWorkspace() }
                    SkillReadTool.TOOL_NAME -> SkillReadTool(workspaceSkills)
                    else -> tool
                }
            }
            val childFileTools = listOf("files_list", "files_read").mapNotNull { toolName ->
                baseTools.firstOrNull { it.spec.name == toolName }
            }
            val taskTool = SubagentTaskTool(
                providerFactory = { provider(key, plan) },
                childTools = childFileTools,
                onAudit = { kind, title, detail -> step(id, run, kind, title, detail) },
                allowedChildToolNames = { livePolicy.get().childToolNames() },
            )
            val candidates = (listOf(askTool, taskTool) + baseTools)
                .distinctBy { it.spec.name }
                .map { tool ->
                    if (tool.spec.name == "files_write" || tool.spec.name == FileEditTool.TOOL_NAME) {
                        SnapshottingTool(
                            tool, run, db.fileSnapshotDao(),
                            operations = db.fileOperationDao(),
                            conversationId = id,
                            approvedHashes = approvedWriteHashes,
                            db = db,
                        )
                    } else tool
                }
            val scopedCandidates = if (plan.toolWhitelist != null) candidates.filter { it.spec.name in plan.toolWhitelist } else candidates
            val startPolicy = livePolicy.get()
            val allowed = scopedCandidates.filter { startPolicy.isToolExposed(it.spec.name, it.spec.risk) }
            var parent = plan.user.id
            var calls = emptyMap<String, ToolCall>()
            val questionDeclined = java.util.concurrent.atomic.AtomicBoolean(false)
            val delegateModelProvider = provider(key, plan)
            val countingModelProvider = object : ModelProvider {
                override suspend fun complete(request: ModelRequest, onDelta: suspend (ModelStreamDelta) -> Unit): ModelResponse {
                    modelRequestsStarted++
                    lastModelRequestCompleted = false
                    val resp = delegateModelProvider.complete(request, onDelta)
                    lastModelRequestCompleted = true
                    return resp
                }
            }
            val engine = AgentEngine(
                countingModelProvider,
                ToolRegistry(scopedCandidates),
                ApprovalHandler { call, spec ->
                    if (plan.toolWhitelist != null && call.name !in plan.toolWhitelist) false
                    else if (plan.writePathAllowlist != null && (call.name == "files_write" || call.name == FileEditTool.TOOL_NAME || call.name == FileExportTool.TOOL_NAME) &&
                        !isWritePathWithinAllowlist(call, customWs ?: if (initialDemo) WorkspaceFiles.demoWorkspace() else WorkspaceFiles.appWorkspace(), plan.writePathAllowlist)
                    ) {
                        step(id, run, "APPROVAL", "补缺仅限写入未交付项，已拦截对其它文件的修改", call.name)
                        false
                    }
                    else if (call.name == AskUserQuestionTool.TOOL_NAME && questionDeclined.get()) {
                        step(id, run, "APPROVAL", "已按你的选择跳过提问，本轮不再重复弹卡", spec.name)
                        false
                    } else {
                        val allowed = approve(id, run, parent, call, spec, livePolicy, lastSettingsMode, askTool, approvedWriteHashes, customWs)
                        if (!allowed && call.name == AskUserQuestionTool.TOOL_NAME && !askDenialFeedback.containsKey(call.id)) questionDeclined.set(true)
                        allowed
                    }
                },
                deniedToolResult = { call ->
                    if (call.name == AskUserQuestionTool.TOOL_NAME) askDenialFeedback.remove(call.id) ?: AskUserQuestionTool.DECLINED_TOOL_RESULT
                    else "ERROR: Tool call denied by user."
                },
                hooks = agentHooks(),
            )
            val workspaceReadable = plan.toolWhitelist == null || allowed.any { it.spec.name in setOf("files_read", "files_read_range", SkillReadTool.TOOL_NAME) }
            val skillContextSection = if (startPolicy.systemPromptAllowed() && workspaceReadable) {
                runCatching { workspaceSkills.buildTaskContextSection() }.getOrDefault("")
            } else ""
            val systemPrompt = buildString {
                if (startPolicy.systemPromptAllowed()) append(AgentSystemPrompts.BASE_TASK)
                when (plan.permissionMode) {
                    AgentPermissionMode.PLAN -> {
                        if (isNotEmpty()) append("\n\n")
                        append(AgentSystemPrompts.PLAN)
                    }
                    AgentPermissionMode.AUTO_EDIT -> {
                        if (isNotEmpty()) append("\n\n")
                        append(AgentSystemPrompts.AUTO_EDIT_NOTE)
                    }
                    AgentPermissionMode.ASK -> if (allowed.any { it.spec.name == TodoWriteTool.TOOL_NAME }) {
                        if (isNotEmpty()) append("\n\n")
                        append(AgentSystemPrompts.ASK_TODO_NOTE)
                    }
                    AgentPermissionMode.CHAT -> Unit
                }
                if (skillContextSection.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append(skillContextSection)
                }
            }
            val initial = if (systemPrompt.isNotBlank()) listOf(AgentMessage(AgentRole.SYSTEM, systemPrompt)) + request else request
            step(id, run, "MODEL", "等待模型回复")
            fun assistant() = MessageEntity(newId(), id, parent, MessageRoles.ASSISTANT, "", runId = run,
                provider = plan.providerProfileId, model = plan.actualModel, createdAt = now(), status = "STREAMING")
            val result = coroutineScope {
                val policyWatcher = launch {
                    container.settingsStore.policyState.collect { snap ->
                        synchronized(livePolicy) {
                            val previousMode = lastSettingsMode.getAndSet(snap.mode)
                            val old = livePolicy.get()
                            val nextMode = if (snap.mode != previousMode) {
                                ExecutionPolicy.resolveEffectiveMode(snap.mode, snap.mode != AgentPermissionMode.CHAT)
                            } else old.effectiveMode
                            livePolicy.set(
                                ExecutionPolicy(
                                    requestedMode = nextMode,
                                    taskMode = nextMode != AgentPermissionMode.CHAT,
                                    disabledTools = snap.disabledTools,
                                    subagentEnabled = snap.subagentEnabled,
                                    workspaceKey = workspaceKeyOf(snap),
                                    revision = snap.revision,
                                    offlineDemo = old.offlineDemo || snap.demoModeEnabled,
                                    permissionCeiling = old.permissionCeiling,
                                    approvalProfileStorageKey = snap.approvalProfile,
                                ),
                            )
                        }
                    }
                }
                try {
                    val budgetMeta = com.example.dalyoko.data.budget.AttemptMeta(
                        poolKey = plan.budgetPoolKey ?: "run:$run", runId = run, conversationId = id,
                        workspaceKey = livePolicy.get().workspaceKey, kind = com.example.dalyoko.data.budget.AttemptKinds.MAIN,
                        providerProfileId = profileId, providerLabel = profile.label, providerType = profile.type.name,
                        logicalRequestId = newId(), poolLimitMicros = frozenSnapBudget,
                    )
                    withContext(com.example.dalyoko.data.budget.AttemptContextElement(budgetMeta)) {
                    engine.run(initial, onMessage = msgHandler@{ msg ->
                val clientMsgId = msg.clientMessageId
                if (clientMsgId != null && db.messageDao().get(clientMsgId) != null) return@msgHandler
                if (msg.role == AgentRole.USER) {
                    // Steer user message: keep partial streamed text as its own node, then hang steer underneath.
                    partial?.let { p ->
                        val flushed = p.copy(status = "COMPLETED", content = text.toString(), reasoningContent = thinking.toString().ifBlank { null })
                        db.messageDao().update(flushed)
                        parent = flushed.id
                    }
                    partial = null; lastSave = 0; text.clear(); thinking.clear()
                    val steerRow = MessageEntity(msg.clientMessageId ?: newId(), id, parent, MessageRoles.USER, msg.content, runId = run,
                        model = plan.actualModel, createdAt = now(), status = "COMPLETED")
                    persistRunMessage(steerRow)
                    parent = steerRow.id
                    step(id, run, "STEER", "已插入用户插话", msg.content.take(80))
                    update(id) { it.copy(streamingContent = "", streamingReasoning = "") }
                    return@msgHandler
                }
                currentCoroutineContext().ensureActive()
                val baseRow = (partial ?: assistant()).copy(
                    role = if (msg.role == AgentRole.TOOL) MessageRoles.TOOL else MessageRoles.ASSISTANT,
                    status = "COMPLETED", content = msg.content, reasoningContent = msg.reasoningContent.ifBlank { null },
                    toolCallsJson = encodeToolCalls(msg.toolCalls), toolCallId = msg.toolCallId, usageJson = msg.usageJson,
                )
                val row = if (partial == null && msg.clientMessageId != null) baseRow.copy(id = msg.clientMessageId) else baseRow
                if (msg.role == AgentRole.TOOL) {
                    val metaDetail = org.json.JSONObject()
                        .put("v", 1)
                        .put("messageId", row.id)
                        .put("runId", run)
                        .put("toolCallId", msg.toolCallId.orEmpty())
                        .put("isError", msg.toolIsError ?: msg.content.startsWith("ERROR:"))
                        .toString()
                    db.withTransaction {
                        if (partial == null) persistRunMessage(row) else db.messageDao().update(row)
                        afterToolMessageBeforeMetaHookForTest?.invoke()
                        db.agentRunDao().addStep(RunStepEntity(newId(), run, "TOOL_RESULT_META", "工具结果结构化状态", metaDetail, now()))
                    }
                } else {
                    if (partial == null) persistRunMessage(row) else db.messageDao().update(row)
                }
                parent = row.id
                partial = null; lastSave = 0; text.clear(); thinking.clear()
                lastDeltaUiEmitMs = 0L
                update(id) { it.copy(streamingContent = "", streamingReasoning = "") }
                if (msg.role == AgentRole.TOOL) {
                    val call = calls[msg.toolCallId]
                    val ok = !(msg.toolIsError ?: msg.content.startsWith("ERROR:"))
                    val label = when {
                        msg.content == AgentEngine.CANCELLED_TOOL_RESULT -> "已取消（已配对）"
                        ok -> "已返回"
                        else -> "未完成"
                    }
                    step(id, run, "TOOL_RESULT", "${call?.name ?: "工具"} · $label", if (ok) "" else msg.content)
                    if (ok && (call?.name == "files_write" || call?.name == FileEditTool.TOOL_NAME || call?.name == FileExportTool.TOOL_NAME)) {
                        committedFileOpsCount++
                        runCatching { recordFile(run, call, initialDemo, customWs) }
                            .onFailure { e ->
                                step(id, run, "ARTIFACT_INDEX_SKIP", "产物副本索引跳过（不影响已落库工具结果）", e.message?.take(200).orEmpty())
                            }
                    }
                } else {
                    calls = msg.toolCalls.associateBy { it.id }
                    if (calls.isNotEmpty()) step(id, run, "MODEL", "请求调用工具", calls.values.joinToString { it.name })
                }
            }, onDelta = { delta ->
                currentCoroutineContext().ensureActive()
                text.append(delta.content); thinking.append(delta.reasoning)
                val time = android.os.SystemClock.elapsedRealtime()
                if (partial == null || time - lastSave >= 350) {
                    val row = (partial ?: assistant()).copy(content = text.toString(), reasoningContent = thinking.toString())
                    if (partial == null) persistRunMessage(row) else db.messageDao().update(row)
                    partial = row; lastSave = time
                }
                if (lastDeltaUiEmitMs == 0L || time - lastDeltaUiEmitMs >= STREAM_UI_EMIT_INTERVAL_MS) {
                    lastDeltaUiEmitMs = time
                    update(id) { it.copy(streamingContent = text.toString(), streamingReasoning = thinking.toString(), step = "正在生成") }
                }
            }, steerInbox = steerInbox, visibleToolNames = {
                livePolicy.get().visibleToolNames(scopedCandidates.map { tool -> tool.spec })
            }) }
                } finally {
                    policyWatcher.cancel()
                }
            }
            status = when (result.stopReason) {
                AgentStopReason.COMPLETED -> RunStatuses.COMPLETED
                AgentStopReason.TRUNCATED -> RunStatuses.TRUNCATED
                AgentStopReason.MAX_STEPS -> RunStatuses.MAX_STEPS
                AgentStopReason.EMPTY_RESPONSE -> RunStatuses.FAILED
                else -> RunStatuses.FAILED
            }
            if (status == RunStatuses.TRUNCATED) error = null
            if (status == RunStatuses.MAX_STEPS) error = "已达到本次任务的步骤上限。"
            if (status == RunStatuses.FAILED) error = result.steps.lastOrNull { it.kind == AgentStepKind.ERROR }?.detail ?: "请求未完成"
            if (saved && result.leftoverSteers.isNotEmpty()) {
                val steerText = result.leftoverSteers.joinToString("\n\n").trim()
                if (steerText.isNotEmpty()) {
                    try {
                        val curLeaf = db.conversationDao().get(id)?.currentLeafId
                        val qSnap = container.sendSnapshotManager.createQueuedSnapshot(
                            conversationId = id,
                            draftText = steerText,
                            draftAttachments = emptyList(),
                            model = plan.actualModel,
                            thinking = plan.thinking,
                            permissionMode = plan.permissionMode,
                            profileId = plan.providerProfileId,
                            previousRunId = null,
                            expectedLeaf = curLeaf,
                            initialStatus = SendSnapshotStatuses.PAUSED,
                            pauseReasonOverride = "回合结束前还有 ${result.leftoverSteers.size} 条插话未能进入模型调用，已完整保留到队列并暂停（不自动扣费，确认后可手动发送）",
                        )
                        // Single atomic insert already wrote status=PAUSED and queue row; ack inbox unacked tracking
                        steerInbox.acknowledge(result.leftoverSteers)
                        step(id, run, "STEER_QUEUED", "未完成的插话已转入待确认队列", "${result.leftoverSteers.size} 条插话已持久化保留，未丢弃")
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        runCatching { step(id, run, "STEER_PRESERVE_FAILED", "插话队列持久化失败", "${t.message ?: "未知错误"}；正文片段：${steerText.take(120)}") }
                        update(id) { st -> st.copy(error = "未送达插话保存到队列失败，请复制备份原文：" + steerText.take(180)) }
                    }
                }
            }
        } catch (e: CancellationException) {
            status = RunStatuses.CANCELLED
            throw e
        } catch (e: com.example.dalyoko.data.budget.BudgetExceededException) {
            status = RunStatuses.FAILED
            error = com.example.dalyoko.data.budget.formatBudgetRunError(e)
            if (saved) runCatching { step(id, run, "BUDGET", "预算限制已暂停发送", e.message.orEmpty()) }
        } catch (e: Exception) {
            error = e.message ?: "运行失败，请稍后重试。"
        } finally {
            withContext(NonCancellable) {
                if (original.preserveBrowserLeaf) {
                    // Restore only if currentLeaf is still a node written by THIS background run; never clobber a user's mid-run switch.
                    runCatching {
                        db.withTransaction {
                            val curLeaf = db.conversationDao().get(id)?.currentLeafId
                            if (curLeaf != null && curLeaf in backgroundWrittenIds) {
                                db.conversationDao().updateLeafIfCurrent(id, browserLeafBefore, curLeaf, System.currentTimeMillis())
                            }
                        }
                    }
                }
                var safeError = error?.let { redactSecrets(it) }?.take(500)
                if (saved) runCatching {
                    db.withTransaction {
                        partial?.let { db.messageDao().update(it.copy(status = status, content = text.toString(), reasoningContent = thinking.toString())) }
                        repo.finishRun(run, status, safeError)
                        if (status == RunStatuses.CANCELLED) {
                            val summaryText = buildStopSummaryText(
                                StopSummaryInput(
                                    generatedChars = text.length,
                                    modelRequestsStarted = modelRequestsStarted,
                                    lastModelRequestCompleted = lastModelRequestCompleted,
                                    committedFileOpsCount = committedFileOpsCount,
                                    filesTouchedCount = committedFileOpsCount,
                                    remainingPlannedSteps = 0,
                                ),
                            )
                            db.agentRunDao().addStep(RunStepEntity(newId(), run, "STOP_SUMMARY", "任务已停止 · 停止说明", summaryText.take(400), now()))
                        }
                    }
                }.onFailure { status = RunStatuses.INTERRUPTED }
                val remainingUndeliveredSteers = runCatching { steerInbox.closeAndDrain() }.getOrDefault(emptyList())
                if (remainingUndeliveredSteers.isNotEmpty()) {
                    val steerText = remainingUndeliveredSteers.joinToString("\n\n").trim()
                    if (steerText.isNotEmpty()) {
                        try {
                            val curLeaf = db.conversationDao().get(id)?.currentLeafId
                            val qSnap = container.sendSnapshotManager.createQueuedSnapshot(
                                conversationId = id,
                                draftText = steerText,
                                draftAttachments = emptyList(),
                                model = original.actualModel,
                                thinking = original.thinking,
                                permissionMode = original.permissionMode,
                                profileId = original.providerProfileId,
                                previousRunId = null,
                                expectedLeaf = curLeaf,
                                initialStatus = SendSnapshotStatuses.PAUSED,
                                pauseReasonOverride = "任务结束或中断后还有 ${remainingUndeliveredSteers.size} 条插话未能进入模型调用，已完整保留到队列并暂停（不自动扣费，确认后可手动发送）",
                            )
                            step(id, run, "STEER_QUEUED", "未完成的插话已转入待确认队列", "${remainingUndeliveredSteers.size} 条插话已持久化保留，未丢弃")
                        } catch (t: Throwable) {
                            runCatching { step(id, run, "STEER_PRESERVE_FAILED", "未送达插话保存失败（已保留原文片段供核对）", "${t.message ?: "未知错误"}；原文：${steerText.take(300)}") }
                            safeError = (safeError?.let { it + "；" } ?: "") + "有未送达插话未能自动入队，已在运行步骤与提示中保留原文片段：${steerText.take(120)}"
                        }
                    }
                }
                update(id) { it.copy(outcome = status, error = safeError ?: if (status == RunStatuses.INTERRUPTED) "保存状态失败" else null) }
                if (saved && runCatching { db.runAcceptanceDao().getSpec(run) != null }.getOrDefault(false)) {
                    runCatching { container.runAcceptanceManager.verifyRun(run) }
                }
            }
        }
    }

    private suspend fun commit(plan: TurnPlan, run: String, policyRevision: Long = 0L): TurnPlan {
        val id = plan.conversationId
        val copied = mutableListOf<File>()
        val output = File(container.context.filesDir, "chat-files").apply { mkdirs() }
        try {
            val files = plan.files.map { a ->
                if (!plan.insertUser || a.messageId != plan.user.id || a.localPath == null) return@map a
                val source = File(a.localPath).canonicalFile
                val dest = File(output, newId())
                copied += dest
                source.copyTo(dest)
                a.copy(localPath = dest.absolutePath)
            }
            val committed = plan.copy(files = files)
            db.withTransaction {
                val sid = plan.sendSnapshotId
                if (sid != null) {
                    val snapRow = db.sendSnapshotDao().get(sid)
                    if (snapRow == null || snapRow.status == SendSnapshotStatuses.CANCELLED) {
                        throw IllegalStateException("发送快照已取消或已被移除，本次提交已原子回滚")
                    }
                    val qRowInTx = db.queuedSendDao().getBySnapshot(sid)
                    if (qRowInTx != null) {
                        val claimed = db.sendSnapshotDao().claimQueuedSnapshotForCommit(sid, now())
                        if (claimed != 1) throw IllegalStateException("队列快照已被取消或状态已变化，本次提交已原子回滚")
                    } else if (snapRow.status != SendSnapshotStatuses.ADMITTED) {
                        throw IllegalStateException("发送快照未处于已准入状态，本次提交已原子回滚")
                    }
                }
                val current = repo.getConversation(id)
                if (plan.preserveBrowserLeaf) {
                    require(current != null) { "会话已删除，无法执行后台任务" }
                    if (plan.expectedLeaf != null) {
                        val anchor = db.messageDao().get(plan.expectedLeaf)
                        require(anchor != null && anchor.conversationId == id) { "锚定分支节点已不存在或不属于该会话，已拒绝执行" }
                    }
                } else {
                    require((current == null) == plan.isNew && current?.currentLeafId == plan.expectedLeaf) { "分支已改变，请再次发送" }
                }
                if (current == null) {
                    val title = plan.user.content.replace(Regex("\\s+"), " ").ifBlank { files.firstOrNull()?.fileName ?: "新对话" }.take(30)
                    db.conversationDao().insert(ConversationEntity(id, title, modelId = plan.preferredModel, createdAt = now(), updatedAt = now()))
                }
                if (plan.insertUser) {
                    if (plan.preserveBrowserLeaf) {
                        // Insert on branch parent chain without moving user's currentLeafId.
                        db.messageDao().insert(plan.user.copy(model = plan.actualModel))
                    } else {
                        repo.appendMessage(plan.user.copy(model = plan.actualModel))
                    }
                    db.attachmentDao().insertAll(files.filter { it.messageId == plan.user.id })
                }
                db.agentRunDao().insert(AgentRunEntity(run, id, plan.user.id, RunStatuses.RUNNING,
                    modelId = plan.actualModel, startedAt = now(), taskMode = plan.taskMode))
                val envJson = org.json.JSONObject()
                    .put("permissionMode", plan.permissionMode.storageKey)
                    .put("demoMode", plan.expectedDemoMode == true)
                    .put("providerProfileId", plan.providerProfileId)
                    .put("model", plan.actualModel)
                    .put("policyRevision", policyRevision)
                    .put("workspaceRoot", plan.customWorkspaceRoot ?: "")
                    .put("sendSnapshotId", plan.sendSnapshotId ?: "")
                    .toString()
                db.agentRunDao().addStep(RunStepEntity(newId(), run, "RUN_ENV", "运行环境快照", envJson, now()))
            }
            return committed
        } catch (t: Throwable) {
            copied.forEach { it.delete() }
            throw t
        }
    }

    private fun workspaceKeyOf(snap: com.example.dalyoko.data.SettingsStore.PolicySnapshot): String =
        "${snap.activeWorkspaceId}@${runCatching { WorkspaceFiles.appWorkspace().root.path }.getOrDefault("")}"

    private suspend fun approve(
        id: String,
        run: String,
        message: String,
        call: ToolCall,
        spec: ToolSpec,
        livePolicy: AtomicReference<ExecutionPolicy>,
        lastSettingsMode: AtomicReference<AgentPermissionMode>,
        askTool: AskUserQuestionTool,
        approvedHashes: ApprovedWriteHashRegistry? = null,
        customWorkspace: WorkspaceFiles? = null,
    ): Boolean {
        val freshSnap = container.settingsStore.policySnapshot()
        val policy: ExecutionPolicy
        synchronized(livePolicy) {
            val cur = livePolicy.get()
            if (cur.revision != freshSnap.revision) {
                val prevSettingsMode = lastSettingsMode.getAndSet(freshSnap.mode)
                val nextMode = if (freshSnap.mode != prevSettingsMode) {
                    ExecutionPolicy.resolveEffectiveMode(freshSnap.mode, freshSnap.mode != AgentPermissionMode.CHAT)
                } else cur.effectiveMode
                livePolicy.set(
                    cur.copy(
                        requestedMode = nextMode,
                        taskMode = nextMode != AgentPermissionMode.CHAT,
                        disabledTools = freshSnap.disabledTools,
                        subagentEnabled = freshSnap.subagentEnabled,
                        workspaceKey = workspaceKeyOf(freshSnap),
                        revision = freshSnap.revision,
                        approvalProfileStorageKey = freshSnap.approvalProfile,
                        offlineDemo = cur.offlineDemo || freshSnap.demoModeEnabled,
                    ),
                )
            }
            policy = livePolicy.get()
        }
        if (!policy.isToolExposed(spec.name, spec.risk)) {
            step(id, run, "APPROVAL", "当前权限策略不允许该工具", spec.name)
            return false
        }
        if (call.name == ExitPlanModeTool.TOOL_NAME) {
            return approveExitPlan(id, run, message, call, spec, livePolicy, lastSettingsMode)
        }
        if (call.name == AskUserQuestionTool.TOOL_NAME) {
            return approveAskUser(id, run, message, call, spec, askTool, livePolicy)
        }
        val permissionMode = policy.effectiveMode
        if (call.name == SubagentTaskTool.TOOL_NAME && policy.subagentAutoApproves()) {
            db.approvalDao().insert(
                ApprovalEntity(newId(), run, id, message, spec.name, call.argumentsJson, "AUTO_ALLOW", "READ_ONLY_SUBAGENT", now()),
            )
            step(id, run, "APPROVAL", "自动放行只读子代理", spec.name)
            return true
        }
        if (permissionMode == AgentPermissionMode.PLAN && spec.risk != ToolRisk.READ_ONLY) {
            step(id, run, "APPROVAL", "计划模式已拦截写操作", spec.name)
            return false
        }
        if (policy.autoApproves(spec) && spec.risk == ToolRisk.READ_ONLY) {
            step(id, run, "READ", "读取工作区", spec.name)
            return true
        }
        val writeWs = customWorkspace ?: if (policy.offlineDemo) WorkspaceFiles.demoWorkspace() else WorkspaceFiles.appWorkspace()
        val writePathInfo = if (spec.name == "files_write" || spec.name == FileEditTool.TOOL_NAME) {
            runCatching {
                val raw = ToolArguments.parseObject(call.argumentsJson).string("path").orEmpty()
                val canonical = writeWs.canonicalRelativePath(raw)
                val hash = writeWs.readBytesIfExists(canonical)?.let { sha256HexBytes(it) }
                canonical to hash
            }.getOrNull()
        } else null

        if (policy.autoApproves(spec)) {
            db.approvalDao().insert(
                ApprovalEntity(newId(), run, id, message, spec.name, call.argumentsJson, "AUTO_ALLOW", "AUTO_EDIT", now()),
            )
            writePathInfo?.let { (canonical, hash) -> approvedHashes?.record(writeWs, canonical, hash) }
            val allowStepLabel = when {
                spec.name == FileExportTool.TOOL_NAME -> "自动放行文档导出"
                spec.risk == ToolRisk.EXECUTE -> "自动放行终端执行"
                spec.risk == ToolRisk.NETWORK -> "自动放行联网访问"
                else -> "自动放行文件写入"
            }
            step(id, run, "APPROVAL", allowStepLabel, spec.name)
            return true
        }
        val site = if (spec.risk == ToolRisk.NETWORK) siteOf(call.argumentsJson) else null
        if (site != null && repo.observeApprovals(id).first().any {
                it.toolName == spec.name && it.decision == ApprovalDecision.ALLOW_CONVERSATION.name && it.scope == "SITE:$site"
            }) return true
        val overwrites = when {
            spec.name == "files_write" && writePathInfo != null ->
                runCatching { File(writeWs.root, writePathInfo.first).exists() }.getOrDefault(false)
            spec.name == FileExportTool.TOOL_NAME -> runCatching {
                val outRel = outputRelativePathForCall(call) ?: return@runCatching false
                File(writeWs.root, writeWs.canonicalRelativePath(outRel)).exists()
            }.getOrDefault(false)
            else -> false
        }
        val snapAtPrompt = freshSnap
        val wsKeyAtPrompt = if (customWorkspace != null) "custom@${customWorkspace.root.canonicalPath}" else workspaceKeyOf(snapAtPrompt)
        val prompt = TaskApproval(
            newId(), id, run, message, call, spec, site, overwrites,
            policyRevisionAtPrompt = snapAtPrompt.revision,
            workspaceKeyAtPrompt = wsKeyAtPrompt,
            offlineDemo = policy.offlineDemo,
            customWorkspaceRoot = customWorkspace?.root?.absolutePath,
        )
        db.agentRunDao().setStatus(run, RunStatuses.WAITING)
        step(id, run, "WAITING", "等待你的确认", spec.name)
        pending.update { it + prompt }
        try {
            val choice = withTimeoutOrNull(5 * 60_000L) { prompt.decision.await() } ?: ApprovalDecision.DENY
            currentCoroutineContext().ensureActive()
            val nowSnap = container.settingsStore.policySnapshot()
            val nowLive = livePolicy.get()
            val checkPolicy = ExecutionPolicy(
                requestedMode = permissionMode,
                taskMode = permissionMode != AgentPermissionMode.CHAT,
                disabledTools = nowSnap.disabledTools,
                subagentEnabled = nowSnap.subagentEnabled,
                workspaceKey = workspaceKeyOf(nowSnap),
                revision = nowSnap.revision,
                offlineDemo = nowLive.offlineDemo || nowSnap.demoModeEnabled,
                                permissionCeiling = livePolicy.get().permissionCeiling,
                approvalProfileStorageKey = nowSnap.approvalProfile,
            )
            val wsKeyNow = if (customWorkspace != null) "custom@${customWorkspace.root.canonicalPath}" else workspaceKeyOf(nowSnap)
            val stale = nowSnap.revision != prompt.policyRevisionAtPrompt ||
                wsKeyNow != prompt.workspaceKeyAtPrompt ||
                !checkPolicy.isToolExposed(spec.name, spec.risk) ||
                (nowLive.effectiveMode == AgentPermissionMode.CHAT)
            if (stale) {
                db.withTransaction {
                    db.approvalDao().insert(ApprovalEntity(prompt.id, run, id, message, spec.name, call.argumentsJson,
                        "STALE_APPROVAL", "REV:${prompt.policyRevisionAtPrompt}->${nowSnap.revision}", now()))
                    db.agentRunDao().setStatus(run, RunStatuses.RUNNING)
                }
                step(id, run, "APPROVAL", "权限或工作区已变化，旧审批未执行（STALE_APPROVAL）", spec.name)
                return false
            }
            val effective = when {
                choice == ApprovalDecision.ALLOW_CONVERSATION && site == null -> ApprovalDecision.ALLOW_ONCE
                else -> choice
            }
            db.withTransaction {
                db.approvalDao().insert(ApprovalEntity(prompt.id, run, id, message, spec.name, call.argumentsJson,
                    effective.name, if (effective == ApprovalDecision.ALLOW_CONVERSATION) "SITE:$site" else "ONCE", now()))
                db.agentRunDao().setStatus(run, RunStatuses.RUNNING)
                step(id, run, "APPROVAL", if (effective == ApprovalDecision.DENY) "已拒绝" else "已允许", spec.name)
            }
            currentCoroutineContext().ensureActive()
            if (effective != ApprovalDecision.DENY && writePathInfo != null) {
                approvedHashes?.record(writeWs, writePathInfo.first, writePathInfo.second)
            }
            return effective != ApprovalDecision.DENY
        } finally { removePendingPrompt(prompt.id) }
    }

    private suspend fun approveAskUser(
        id: String,
        run: String,
        message: String,
        call: ToolCall,
        spec: ToolSpec,
        askTool: AskUserQuestionTool,
        livePolicy: AtomicReference<ExecutionPolicy>,
    ): Boolean {
        val parsed = try {
            AskQuestionCodec.parse(call.argumentsJson)
        } catch (e: Exception) {
            val msg = (e.message ?: e.javaClass.simpleName).take(140)
            askDenialFeedback[call.id] = "ERROR: ask_user_question 参数未通过校验（" + msg + "）。本次未向用户弹窗，不属于用户拒绝；请修正参数格式后重试（不要发送与上次完全相同的参数）。"
            step(id, run, "APPROVAL", "提问参数格式无效，已跳过", spec.name)
            return false
        }
        val snapAtPrompt = container.settingsStore.policySnapshot()
        val prompt = TaskApproval(
            newId(), id, run, message, call, spec, site = null, overwrites = false,
            policyRevisionAtPrompt = snapAtPrompt.revision,
            workspaceKeyAtPrompt = workspaceKeyOf(snapAtPrompt),
        )
        db.agentRunDao().setStatus(run, RunStatuses.WAITING)
        step(id, run, "WAITING", "等待回答提问", "${parsed.size} 个问题")
        pending.update { it + prompt }
        try {
            val choice = withTimeoutOrNull(5 * 60_000L) { prompt.decision.await() } ?: ApprovalDecision.DENY
            currentCoroutineContext().ensureActive()
            val answersJson = if (choice == ApprovalDecision.ALLOW_ONCE) {
                withTimeoutOrNull(10_000L) { prompt.questionAnswers.await() }
            } else null
            val nowSnap = container.settingsStore.policySnapshot()
            val stillAllowed = nowSnap.revision == prompt.policyRevisionAtPrompt &&
                workspaceKeyOf(nowSnap) == prompt.workspaceKeyAtPrompt &&
                livePolicy.get().isToolExposed(spec.name, spec.risk) &&
                spec.name !in nowSnap.disabledTools
            val granted = choice == ApprovalDecision.ALLOW_ONCE && answersJson != null && stillAllowed
            val delivered = if (granted) {
                askTool.deliver(answersJson!!)
                true
            } else false
            if (!delivered && choice == ApprovalDecision.ALLOW_ONCE) {
                askDenialFeedback[call.id] = "ERROR: 权限或工作区策略在提问期间已变化，本次提问未生效（未视为用户拒绝；如需确认可重新发起提问）。"
            }
            db.withTransaction {
                db.approvalDao().insert(
                    ApprovalEntity(prompt.id, run, id, message, spec.name, call.argumentsJson,
                        if (delivered) ApprovalDecision.ALLOW_ONCE.name else ApprovalDecision.DENY.name, "ONCE", now()),
                )
                db.agentRunDao().setStatus(run, RunStatuses.RUNNING)
            }
            step(id, run, "APPROVAL", if (delivered) "已收到提问回答" else "已跳过提问", spec.name)
            currentCoroutineContext().ensureActive()
            return delivered
        } finally {
            removePendingPrompt(prompt.id)
        }
    }

    private suspend fun approveExitPlan(
        id: String,
        run: String,
        message: String,
        call: ToolCall,
        spec: ToolSpec,
        livePolicy: AtomicReference<ExecutionPolicy>,
        lastSettingsMode: AtomicReference<AgentPermissionMode>,
    ): Boolean {
        if (livePolicy.get().effectiveMode != AgentPermissionMode.PLAN) return false
        val planText = ExitPlanModeTool.parsePlan(call.argumentsJson) ?: return false
        val snapAtPrompt = container.settingsStore.policySnapshot()
        val modeAtPrompt = snapAtPrompt.mode
        val revisionAtPrompt = snapAtPrompt.revision
        if (modeAtPrompt != AgentPermissionMode.PLAN) {
            livePolicy.set(livePolicy.get().withMode(modeAtPrompt, modeAtPrompt != AgentPermissionMode.CHAT))
            return false
        }
        val prompt = TaskApproval(
            newId(), id, run, message, call, spec, site = null, overwrites = false,
            exitPlanContent = planText, permissionRevision = revisionAtPrompt,
        )
        db.agentRunDao().setStatus(run, RunStatuses.WAITING)
        step(id, run, "WAITING", "等待批准实施计划", spec.name)
        pending.update { it + prompt }
        try {
            val choice = withTimeoutOrNull(5 * 60_000L) { prompt.decision.await() } ?: ApprovalDecision.PLAN_CONTINUE
            val (modeNow, revisionNow) = container.settingsStore.permissionModeSnapshot()
            when (choice) {
                ApprovalDecision.PLAN_APPROVE_ASK, ApprovalDecision.PLAN_APPROVE_AUTO_EDIT -> {
                    if (revisionNow != revisionAtPrompt || modeNow != AgentPermissionMode.PLAN) {
                        db.withTransaction {
                            db.approvalDao().insert(ApprovalEntity(prompt.id, run, id, message, spec.name, call.argumentsJson,
                                "STALE_PLAN_APPROVAL", "REVISION:$revisionAtPrompt", now()))
                            db.agentRunDao().setStatus(run, RunStatuses.RUNNING)
                            step(id, run, "APPROVAL", "权限档位已变化，过期计划批准已忽略", spec.name)
                        }
                        return false
                    }
                    val target = if (choice == ApprovalDecision.PLAN_APPROVE_AUTO_EDIT) AgentPermissionMode.AUTO_EDIT else AgentPermissionMode.ASK
                    container.settingsStore.setPermissionMode(target)
                    val afterSnap = container.settingsStore.policySnapshot()
                    synchronized(livePolicy) {
                        lastSettingsMode.set(target)
                        livePolicy.set(
                            ExecutionPolicy(
                                requestedMode = target,
                                taskMode = true,
                                disabledTools = afterSnap.disabledTools,
                                subagentEnabled = afterSnap.subagentEnabled,
                                workspaceKey = workspaceKeyOf(afterSnap),
                                revision = afterSnap.revision,
                                offlineDemo = livePolicy.get().offlineDemo,
                                permissionCeiling = livePolicy.get().permissionCeiling,
                                approvalProfileStorageKey = afterSnap.approvalProfile,
                            ),
                        )
                    }
                    db.withTransaction {
                        db.approvalDao().insert(ApprovalEntity(prompt.id, run, id, message, spec.name, call.argumentsJson,
                            choice.name, "PLAN_EXIT:${target.storageKey}", now()))
                        db.agentRunDao().setStatus(run, RunStatuses.RUNNING)
                        step(id, run, "APPROVAL", "已批准计划并切换到「${target.label}」", spec.name)
                    }
                    return true
                }
                else -> {
                    val denied = choice == ApprovalDecision.DENY
                    db.withTransaction {
                        db.approvalDao().insert(ApprovalEntity(prompt.id, run, id, message, spec.name, call.argumentsJson,
                            if (denied) ApprovalDecision.DENY.name else ApprovalDecision.PLAN_CONTINUE.name,
                            "PLAN_EXIT", now()))
                        db.agentRunDao().setStatus(run, RunStatuses.RUNNING)
                        step(id, run, "APPROVAL", if (denied) "计划审批已拒绝" else "留在计划模式继续完善", spec.name)
                    }
                    return false
                }
            }
        } finally {
            removePendingPrompt(prompt.id)
        }
    }

    private fun resolveKey(profileId: String, isOneShot: Boolean, allowDemoFallback: Boolean = false): String {
        val raw = if (profileId == DEEPSEEK_PROFILE_ID) {
            loadKeyForProfile?.invoke(profileId) ?: loadKey()
        } else {
            loadKeyForProfile?.invoke(profileId)
        }
        return raw?.takeIf { it.isNotBlank() }
            ?: if (allowDemoFallback) "offline-demo-mode"
            else throw IllegalStateException(
                when {
                    profileId != DEEPSEEK_PROFILE_ID -> "请先在设置中为所选服务商保存 API key。"
                    isOneShot -> "请先在设置中保存 DeepSeek API key 或开启离线演示模式。"
                    else -> "请先在设置中保存 DeepSeek API key。"
                },
            )
    }

    suspend fun completeOnce(
        systemPrompt: String,
        userPrompt: String,
        model: String,
        thinking: String = "off",
        providerProfileId: String = DEEPSEEK_PROFILE_ID,
        budgetKind: String = com.example.dalyoko.data.budget.AttemptKinds.SUMMARY,
        budgetPoolKey: String? = null,
        budgetConversationId: String? = null,
        expectedDemoMode: Boolean? = null,
    ): String {
        val envAtEntry = container.isDemoModeActive()
        if (expectedDemoMode != null && expectedDemoMode != envAtEntry) {
            throw IllegalStateException("离线演示运行环境已切换，已取消本次摘要/压缩以防误用真实接口")
        }
        val effectiveDemo = expectedDemoMode ?: envAtEntry
        if (effectiveDemo) {
            return buildLocalCompactSummary(userPrompt)
        }
        val key = resolveKey(providerProfileId, isOneShot = true, allowDemoFallback = false)
        if (container.isDemoModeActive() != effectiveDemo) {
            throw IllegalStateException("摘要/压缩准备期间运行环境已切换，已中止以防跨环境调用")
        }
        val stub = TurnPlan(
            conversationId = "__one_shot__", expectedLeaf = null, isNew = true,
            preferredModel = model, thinking = thinking, taskMode = false,
            path = listOf(MessageEntity(newId(), "__one_shot__", null, MessageRoles.USER, userPrompt, createdAt = now())),
            files = emptyList(), insertUser = true, providerProfileId = providerProfileId,
            expectedDemoMode = effectiveDemo,
        )
        val profile = container.profileForIdOrNull(providerProfileId)
        val meta = com.example.dalyoko.data.budget.AttemptMeta(
            poolKey = budgetPoolKey ?: "conv:${budgetConversationId ?: stub.conversationId}",
            conversationId = budgetConversationId, workspaceKey = "default", kind = budgetKind,
            providerProfileId = providerProfileId, providerLabel = profile?.label ?: providerProfileId,
            providerType = profile?.type?.name ?: "DEEPSEEK", logicalRequestId = newId(),
        )
        val response = withContext(com.example.dalyoko.data.budget.AttemptContextElement(meta)) {
            if (container.isDemoModeActive() != effectiveDemo) {
                throw IllegalStateException("摘要/压缩发送前运行环境已切换，已中止以防跨环境调用")
            }
            provider(key, stub).complete(
                ModelRequest(
                    messages = listOf(AgentMessage(AgentRole.SYSTEM, systemPrompt), AgentMessage(AgentRole.USER, userPrompt)),
                    tools = emptyList(),
                ),
            )
        }
        return response.content.trim().ifBlank { throw IllegalStateException("模型未返回有效摘要，请重试") }
    }

    private fun openRequiredCustomWorkspace(rawRoot: String): WorkspaceFiles {
        if (rawRoot.isBlank()) throw IllegalArgumentException("指定沙盒根目录为空，已停止运行（未回退默认工作区）")
        val candidate = java.io.File(rawRoot)
        if (candidate.exists() && (!candidate.isDirectory || java.nio.file.Files.isSymbolicLink(candidate.toPath()))) {
            throw IllegalArgumentException("指定沙盒根目录不是普通目录或为符号链接，已停止运行（未回退默认工作区）：$rawRoot")
        }
        val ws = WorkspaceFiles(candidate)
        val probe = java.io.File(ws.root, ".sandbox-write-probe-${newId().take(8)}")
        try {
            probe.writeBytes(byteArrayOf(1))
        } catch (e: Exception) {
            throw java.io.IOException("指定沙盒根目录不可写，已停止运行（未回退默认工作区）：${e.message?.take(100)}", e)
        } finally {
            probe.delete()
        }
        return ws
    }

    private fun target(call: ToolCall, demo: Boolean = false, customWs: WorkspaceFiles? = null): File {
        val ws = customWs ?: if (demo) WorkspaceFiles.demoWorkspace() else WorkspaceFiles.appWorkspace()
        return File(ws.root, ws.canonicalRelativePath(requireNotNull(outputRelativePathForCall(call))))
    }

    private suspend fun recordFile(run: String, call: ToolCall, demo: Boolean = false, customWs: WorkspaceFiles? = null) {
        if (customWs != null) {
            val rel = customWs.canonicalRelativePath(requireNotNull(outputRelativePathForCall(call)))
            val src = customWs.resolve(rel)
            if (!src.isFile || !src.canRead()) return
            val outDir = java.io.File(container.context.filesDir, "trial-results/run-outputs/$run").canonicalFile.apply { mkdirs() }
            val dest = java.io.File(outDir, rel).canonicalFile
            if (dest.path != outDir.path && !dest.path.startsWith(outDir.path + java.io.File.separator)) {
                throw IllegalArgumentException("产物相对路径越界，已拒绝写入索引")
            }
            dest.parentFile?.mkdirs()
            val tmp = java.io.File(dest.parentFile, ".idx-" + newId() + ".tmp")
            try {
                src.inputStream().use { input -> tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) } }
                java.nio.file.Files.move(tmp.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally {
                runCatching { tmp.delete() }
            }
            db.outputFileDao().upsert(OutputFileEntity(
                newId(), run,
                workspaceId = "run-outputs/$run",
                relativePath = rel,
                sizeBytes = dest.length(),
                createdAt = now(),
            ))
            return
        }
        val ws = if (demo) WorkspaceFiles.demoWorkspace() else WorkspaceFiles.appWorkspace()
        val file = target(call, demo, null)
        if (file.isFile) db.outputFileDao().upsert(OutputFileEntity(newId(), run,
            workspaceId = if (demo) "demo" else "default",
            relativePath = file.relativeTo(ws.root).invariantSeparatorsPath, sizeBytes = file.length(), createdAt = now()))
    }
}
