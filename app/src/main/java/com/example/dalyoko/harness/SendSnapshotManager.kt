package com.example.dalyoko.harness

import androidx.room.withTransaction
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.ProviderBaseUrlValidator
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.QueuedSendEntity
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.SendSnapshotEntity
import com.example.dalyoko.data.local.decodeToolCalls
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object SendSnapshotStatuses {
    const val PREPARED = "PREPARED"
    const val QUEUED = "QUEUED"
    const val PAUSED = "PAUSED"
    const val ADMITTED = "ADMITTED"
    const val CONSUMED = "CONSUMED"
    const val CANCELLED = "CANCELLED"
}

data class AdmitResult(val ok: Boolean, val reason: String? = null)

class SendSnapshotManager(private val container: AppContainer) {
    internal var afterCreateQueuedSnapshotCommitHookForTest: (suspend () -> Unit)? = null
    internal var afterAdmitValidateBeforeCommitHookForTest: (suspend (String) -> Unit)? = null
    private val db get() = container.database

    suspend fun createFromPlan(plan: TurnPlan, status: String = SendSnapshotStatuses.PREPARED, ensureBudgetPool: Boolean = true): SendSnapshotEntity =
        withContext(Dispatchers.IO) {
            val profile = container.profileForIdOrNull(plan.providerProfileId)
                ?: throw IllegalArgumentException("所选服务商配置不存在或已删除，请重新选择服务商")
            val policy = container.settingsStore.policySnapshot()
            val demo = container.settingsStore.demoModeEnabled.first()
            val baseUrl = normalizedBaseUrl(profile.baseUrl)
            // N65: apply checkpoint attachment selection centrally on snapshot creation so checkpoint extras outside
            // visible history are frozen into the manifest (idempotent for callers that already applied it).
            val effectivePlan = plan.withCheckpointAttachmentSelection(db)
            val stamps = effectivePlan.selectedFiles.map { it.toStamp() }
            val nowMs = now()
            val cfg = container.settingsStore.budgetConfigSnapshot()
            val budgetInputEstimate: Pair<Long, Long?> = runCatching {
                val (msgs, specs) = buildReadOnlyRequestProjection(container, effectivePlan)
                val prev = container.budgetGate.previewEstimate(
                    messages = msgs, tools = specs, model = effectivePlan.actualModel,
                    providerProfileId = profile.id, host = baseUrl.toHttpUrlOrNull()?.host.orEmpty(),
                    providerType = profile.type.name, defaultMaxTokens = cfg.limits.maxOutputTokens,
                    poolKey = effectivePlan.budgetPoolKey,
                )
                (prev.estimate.upperInputTokens to prev.highCnyMicros)
            }.getOrElse { estimateTokens(effectivePlan) to null }
            if (ensureBudgetPool) {
                val poolKeyToFreeze = effectivePlan.budgetPoolKey ?: "task:user:${effectivePlan.user.id}"
                db.budgetDao().insertPoolIgnore(
                    com.example.dalyoko.data.local.BudgetPoolEntity(
                        poolKey = poolKeyToFreeze,
                        limitMicros = cfg.limits.taskLimitMicros,
                        maxRequests = cfg.limits.taskMaxRequests,
                        createdAt = nowMs, updatedAt = nowMs,
                    ),
                )
            }
            val snap = SendSnapshotEntity(
                id = newId(),
                conversationId = effectivePlan.conversationId,
                providerProfileId = profile.id,
                providerLabel = profile.label,
                baseUrl = baseUrl,
                endpointHost = baseUrl.toHttpUrlOrNull()?.host.orEmpty(),
                credentialVersion = container.apiKeyStore.credentialVersion(profile.id),
                model = effectivePlan.preferredModel,
                thinking = effectivePlan.thinking,
                expectedLeaf = effectivePlan.expectedLeaf,
                permissionMode = effectivePlan.permissionMode.storageKey,
                taskMode = effectivePlan.taskMode,
                policyRevision = policy.revision,
                attachmentManifestJson = encodeAttachmentStamps(stamps),
                demoMode = demo,
                draftText = effectivePlan.user.content,
                status = status,
                createdAt = nowMs,
                updatedAt = nowMs,
                previousRunId = null,
                resultLeafId = null,
                estimatedInputTokens = budgetInputEstimate.first,
                editMessageId = effectivePlan.editMessageId,
                retryMessageId = if (!effectivePlan.insertUser) effectivePlan.user.id else null,
                historyLimit = effectivePlan.historyLimit,
                includeFiles = effectivePlan.includeFiles,
                budgetLimitMicros = cfg.limits.taskLimitMicros,
                estimatedCostMicros = budgetInputEstimate.second,
            )
            db.sendSnapshotDao().upsert(snap)
            snap
        }

    suspend fun updateFromPlan(
        id: String,
        plan: TurnPlan,
        clearPreviousRun: Boolean = false,
    ): SendSnapshotEntity = withContext(Dispatchers.IO) {
        val existingBefore = db.sendSnapshotDao().get(id) ?: return@withContext createFromPlan(plan)
        if (existingBefore.status == SendSnapshotStatuses.CANCELLED) return@withContext existingBefore
        val fresh = createFromPlan(plan, SendSnapshotStatuses.PREPARED, ensureBudgetPool = false)
        if (fresh.id != id) db.sendSnapshotDao().delete(fresh.id)
        db.withTransaction {
            val cur = db.sendSnapshotDao().get(id)
            if (cur == null || cur.status == SendSnapshotStatuses.CANCELLED) {
                cur ?: existingBefore
            } else {
                val merged = fresh.copy(
                    id = id,
                    createdAt = cur.createdAt,
                    previousRunId = if (clearPreviousRun) null else cur.previousRunId,
                    resultLeafId = if (clearPreviousRun) null else cur.resultLeafId,
                    pauseReason = null,
                    status = SendSnapshotStatuses.PREPARED,
                )
                db.sendSnapshotDao().upsert(merged)
                merged
            }
        }
    }

    suspend fun createQueuedSnapshot(
        conversationId: String,
        draftText: String,
        draftAttachments: List<com.example.dalyoko.data.local.AttachmentEntity>,
        model: String,
        thinking: String,
        permissionMode: AgentPermissionMode,
        profileId: String,
        previousRunId: String?,
        expectedLeaf: String?,
        baseUrlOverride: String? = null,
        credentialVersionOverride: String? = null,
        demoModeOverride: Boolean? = null,
        policyRevisionOverride: Long? = null,
        initialStatus: String = SendSnapshotStatuses.QUEUED,
        pauseReasonOverride: String? = null,
        snapshotIdOverride: String? = null,
    ): SendSnapshotEntity = withContext(Dispatchers.IO) {
        val snap = prepareQueuedSnapshotEntity(
            conversationId = conversationId, draftText = draftText, draftAttachments = draftAttachments,
            model = model, thinking = thinking, permissionMode = permissionMode, profileId = profileId,
            previousRunId = previousRunId, expectedLeaf = expectedLeaf, baseUrlOverride = baseUrlOverride,
            credentialVersionOverride = credentialVersionOverride, demoModeOverride = demoModeOverride,
            policyRevisionOverride = policyRevisionOverride, initialStatus = initialStatus,
            pauseReasonOverride = pauseReasonOverride, snapshotIdOverride = snapshotIdOverride,
        )
        db.withTransaction { insertPreparedQueuedSnapshotInTx(snap) }
        afterCreateQueuedSnapshotCommitHookForTest?.invoke()
        snap
    }

    internal suspend fun prepareQueuedSnapshotEntity(
        conversationId: String,
        draftText: String,
        draftAttachments: List<com.example.dalyoko.data.local.AttachmentEntity>,
        model: String,
        thinking: String,
        permissionMode: AgentPermissionMode,
        profileId: String,
        previousRunId: String?,
        expectedLeaf: String?,
        baseUrlOverride: String? = null,
        credentialVersionOverride: String? = null,
        demoModeOverride: Boolean? = null,
        policyRevisionOverride: Long? = null,
        initialStatus: String = SendSnapshotStatuses.QUEUED,
        pauseReasonOverride: String? = null,
        snapshotIdOverride: String? = null,
    ): SendSnapshotEntity {
        val profile = container.profileForIdOrNull(profileId)
            ?: throw IllegalArgumentException("所选服务商配置不存在或已删除，请重新选择服务商")
        val policy = container.settingsStore.policySnapshot()
        val demo = container.settingsStore.demoModeEnabled.first()
        val baseUrl = baseUrlOverride ?: normalizedBaseUrl(profile.baseUrl)
        // N75: when branch has a context checkpoint, project selected checkpoint attachments onto queue manifest too
        // (preserving DB attachment ids for checkpoint extras so buildPlanForSnapshot allowedAttachmentIds keeps them,
        // while never picking up checkpoint attachments added AFTER enqueue). Without checkpoint keep exact draft stamps.
        val stamps: List<AttachmentStamp> = run {
            val chat = db.conversationDao().get(conversationId)
            val allRows = db.messageDao().getByConversation(conversationId)
            val allFiles = db.attachmentDao().getByConversation(conversationId)
            val safeModel = model.ifBlank { profile.defaultModel }
            val proj = runCatching {
                planTurn(
                    id = conversationId, conversation = chat, all = allRows, attachments = allFiles,
                    text = draftText, drafts = draftAttachments, model = safeModel, thinking = thinking,
                    taskMode = permissionMode != AgentPermissionMode.CHAT, permissionMode = permissionMode, providerProfileId = profileId,
                ).withCheckpointAttachmentSelection(db)
            }.getOrNull()
            if (proj != null && proj.selectedAttachmentIds != null) {
                val draftStampsByPath = draftAttachments.map { it.toStamp() }.associateBy { it.localPath }
                proj.selectedFiles.map { a -> draftStampsByPath[a.localPath] ?: a.toStamp() }.distinctBy { it.id }
            } else {
                draftAttachments.map { it.toStamp() }
            }
        }
        val resultLeaf = previousRunId?.let { runId -> resultLeafOf(conversationId, runId) }
        val nowMs = now()
        val cfg = container.settingsStore.budgetConfigSnapshot()
        return SendSnapshotEntity(
            id = snapshotIdOverride ?: newId(),
            conversationId = conversationId,
            providerProfileId = profile.id,
            providerLabel = profile.label,
            baseUrl = baseUrl,
            endpointHost = baseUrl.toHttpUrlOrNull()?.host.orEmpty(),
            credentialVersion = credentialVersionOverride ?: container.apiKeyStore.credentialVersion(profile.id),
            model = model,
            thinking = thinking,
            expectedLeaf = expectedLeaf,
            permissionMode = permissionMode.storageKey,
            taskMode = permissionMode != AgentPermissionMode.CHAT,
            policyRevision = policyRevisionOverride ?: policy.revision,
            attachmentManifestJson = encodeAttachmentStamps(stamps),
            demoMode = demoModeOverride ?: demo,
            draftText = draftText.trim(),
            status = initialStatus,
            pauseReason = pauseReasonOverride,
            createdAt = nowMs,
            updatedAt = nowMs,
            previousRunId = previousRunId,
            resultLeafId = resultLeaf,
            estimatedInputTokens = (draftText.length / 3L) + 32L + draftAttachments.sumOf { (it.sizeBytes / 8).coerceAtLeast(64L) },
            budgetLimitMicros = cfg.limits.taskLimitMicros,
            estimatedCostMicros = null,
        )
    }

    /** Inserts snapshot + queued_sends row inside the CALLER's Room transaction (never opens its own withContext/withTransaction). */
    internal suspend fun insertPreparedQueuedSnapshotInTx(snap: SendSnapshotEntity) {
        db.sendSnapshotDao().upsert(snap)
        val position = (db.queuedSendDao().maxPosition(snap.conversationId) ?: 0L) + 1L
        db.queuedSendDao().insert(
            QueuedSendEntity(snap.id, snap.id, snap.conversationId, position, snap.createdAt, snap.createdAt),
        )
    }

    // checkActiveProfile=true (default): also requires activeProviderId == snap.providerProfileId. Queue and snapshot-backed
    // scheduled tasks use this conservative check; callers wanting provider-pinned routing pass fixedBranchAnchor / explicit path.
    suspend fun validate(
        id: String,
        checkBranchAnchor: Boolean = true,
        checkActiveProfile: Boolean = true,
        fixedBranchAnchor: Boolean = false,
    ): String? = withContext(Dispatchers.IO) {
        val snap = db.sendSnapshotDao().get(id) ?: return@withContext "发送快照不存在或已清理"
        val profile = container.profileForIdOrNull(snap.providerProfileId)
            ?: return@withContext "服务商配置已删除或不可用，请重新选择服务商"
        if (checkActiveProfile) {
            val activeId = container.settingsStore.activeProviderId.first()
            if (activeId != snap.providerProfileId) {
                return@withContext "活动服务商已切换，已暂停旧请求，请重新确认服务商后发送"
            }
        }
        if (normalizedBaseUrl(profile.baseUrl) != snap.baseUrl) {
            return@withContext "服务商地址已变更，请重新确认发送目标"
        }
        val demoNow = container.settingsStore.demoModeEnabled.first()
        if (demoNow != snap.demoMode) {
            return@withContext "离线演示模式已切换，请重新确认发送环境"
        }
        val policy = container.settingsStore.policySnapshot()
        if (policy.revision != snap.policyRevision) {
            return@withContext "权限或工具授权版本已变化，请重新确认权限范围"
        }
        if (!demoNow) {
            if (container.apiKeyStore.credentialVersion(snap.providerProfileId) != snap.credentialVersion ||
                !container.apiKeyStore.hasKey(snap.providerProfileId)
            ) {
                return@withContext "服务商凭据已变更或未保存 API Key，请重新确认凭据"
            }
        }
        if (fixedBranchAnchor) {
            // Fixed-branch background task: validate bound node exists and belongs to conversation, never require browsing leaf == bound leaf
            val conv = db.conversationDao().get(snap.conversationId)
                ?: return@withContext "任务所属会话已不存在，无法按固定分支执行"
            val bound = snap.expectedLeaf
            if (bound != null) {
                val node = db.messageDao().get(bound)
                if (node == null || node.conversationId != snap.conversationId) {
                    return@withContext "任务绑定的分支节点不存在或不属于该会话"
                }
            }
        } else if (checkBranchAnchor) {
            val conv = db.conversationDao().get(snap.conversationId)
            if (snap.previousRunId != null) {
                if (conv == null) return@withContext "会话分支已删除或变化，请重新确认"
            } else if (conv == null) {
                if (snap.expectedLeaf != null) return@withContext "会话分支已删除或变化，请重新确认"
            } else if (conv.currentLeafId != snap.expectedLeaf) {
                return@withContext "分支锚点已变化，请重新确认分支位置"
            }
        }
        if (snap.previousRunId != null) {
            val prevRun = db.agentRunDao().get(snap.previousRunId)
            if (prevRun == null || prevRun.conversationId != snap.conversationId || prevRun.status != RunStatuses.COMPLETED) {
                return@withContext "前一轮未自然完成，队列已暂停，请确认后手动发送"
            }
            if (!fixedBranchAnchor) {
                val conv = db.conversationDao().get(snap.conversationId)
                val targetLeaf = resultLeafOf(snap.conversationId, snap.previousRunId) ?: snap.expectedLeaf
                if (conv != null && targetLeaf != null && conv.currentLeafId != targetLeaf) {
                    return@withContext "分支锚点已变化（已离开前一轮结果节点），队列已暂停"
                }
                if (targetLeaf != null && targetLeaf != snap.resultLeafId) {
                    db.sendSnapshotDao().updateChainLeafIfNotCancelled(snap.id, targetLeaf, targetLeaf, now())
                }
            }
        }
        val stamps = try {
            decodeAttachmentStampsOrThrow(snap.attachmentManifestJson)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            return@withContext "附件清单数据损坏，已暂停发送以防漏发附件（请重新添加附件后再发送）"
        }
        for (stamp in stamps) {
            val path = stamp.localPath
            if (path != null) {
                val f = File(path)
                if (!f.isFile || f.length() != stamp.sizeBytes) {
                    return@withContext "附件缺失或大小已变化：${stamp.fileName}"
                }
                if (stamp.sha256 != null && runCatching { sha256Hex(f) }.getOrNull() != stamp.sha256) {
                    return@withContext "附件内容已变化，请重新添加：${stamp.fileName}"
                }
            } else if (stamp.remoteFileId == null) {
                return@withContext "附件不可用：${stamp.fileName}"
            }
        }
        null
    }

    suspend fun admit(id: String, fixedBranchAnchor: Boolean = false): AdmitResult =
        admitInternal(id, fixedBranchAnchor, mode = 0)

    internal suspend fun admitForAutoQueue(id: String): AdmitResult =
        admitInternal(id, fixedBranchAnchor = false, mode = 1)

    internal suspend fun admitForManualQueue(id: String, fixedBranchAnchor: Boolean = false): AdmitResult =
        admitInternal(id, fixedBranchAnchor = fixedBranchAnchor, mode = 2)

    private suspend fun admitInternal(id: String, fixedBranchAnchor: Boolean, mode: Int): AdmitResult = withContext(Dispatchers.IO) {
        val reason = validate(id, fixedBranchAnchor = fixedBranchAnchor)
        afterAdmitValidateBeforeCommitHookForTest?.invoke(id)
        if (reason != null) {
            db.sendSnapshotDao().updateStatusIfNotCancelled(id, SendSnapshotStatuses.PAUSED, reason, now())
            return@withContext AdmitResult(false, reason)
        }
        val ts = now()
        val updated = when (mode) {
            1 -> db.sendSnapshotDao().admitQueuedIfPresent(id, ts)
            2 -> db.sendSnapshotDao().updateStatusFrom(
                id, SendSnapshotStatuses.ADMITTED, null, ts,
                listOf(SendSnapshotStatuses.QUEUED, SendSnapshotStatuses.PAUSED, SendSnapshotStatuses.PREPARED),
            )
            else -> db.sendSnapshotDao().admitUnlessCancelled(id, ts)
        }
        if (updated == 1) AdmitResult(true, null)
        else AdmitResult(false, "发送快照已被取消、移除或状态已变化，已阻止准入")
    }

    suspend fun admitForExecution(id: String, plan: TurnPlan) = withContext(Dispatchers.IO) {
        val snap = db.sendSnapshotDao().get(id)
        if (snap == null || snap.status != SendSnapshotStatuses.ADMITTED) {
            db.sendSnapshotDao().updateStatusIfNotCancelled(id, SendSnapshotStatuses.PAUSED, "发送快照未处于已准入状态，已阻止绕过复核执行", now())
            throw IllegalStateException("发送快照未通过准入校验，已阻止发送（请检查后重试）")
        }
        if (plan.providerProfileId != snap.providerProfileId ||
            plan.preferredModel != snap.model ||
            plan.thinking != snap.thinking
        ) {
            db.sendSnapshotDao().updateStatusIfNotCancelled(id, SendSnapshotStatuses.PAUSED, "执行参数与已确认快照不一致", now())
            throw IllegalStateException("执行参数与已确认的发送快照不一致，已阻止发送")
        }
        val reason = validate(id, fixedBranchAnchor = plan.fixedBranchAnchor)
        if (reason != null) {
            db.sendSnapshotDao().updateStatusIfNotCancelled(id, SendSnapshotStatuses.PAUSED, reason, now())
            throw IllegalStateException(reason)
        }
        afterAdmitForExecutionBeforeCommitHookForTest?.invoke()
    }

    suspend fun buildPlanForSnapshot(snap: SendSnapshotEntity, branchLeafOverride: String? = null, budgetPoolKeyOverride: String? = null, forceBranchLeafOverride: Boolean = false): TurnPlan = withContext(Dispatchers.IO) {
        container.recovered.await()
        val chat = db.conversationDao().get(snap.conversationId)?.let { c0 -> if (branchLeafOverride != null || forceBranchLeafOverride) c0.copy(currentLeafId = branchLeafOverride) else c0 }
        val allRows = db.messageDao().getByConversation(snap.conversationId)
        val allFiles = db.attachmentDao().getByConversation(snap.conversationId)
        val stamps = decodeAttachmentStampsOrThrow(snap.attachmentManifestJson)
        val drafts = stamps.map { it.toDraftAttachment(snap.conversationId) }
            .filter { d -> allFiles.none { it.id == d.id } }
        val permission = AgentPermissionMode.fromStorage(snap.permissionMode)
        val base = planTurn(
            id = snap.conversationId,
            conversation = chat,
            all = allRows,
            attachments = allFiles,
            text = snap.draftText,
            drafts = drafts,
            model = snap.model,
            thinking = snap.thinking,
            taskMode = snap.taskMode,
            editId = snap.editMessageId,
            retryId = snap.retryMessageId,
            permissionMode = permission,
            providerProfileId = snap.providerProfileId,
        )
        base.copy(
            historyLimit = snap.historyLimit,
            includeFiles = snap.includeFiles,
            sendSnapshotId = snap.id,
            editMessageId = snap.editMessageId,
            budgetPoolKey = budgetPoolKeyOverride ?: "task:user:${base.user.id}",
        ).withCheckpointAttachmentSelection(db, allowedAttachmentIds = stamps.mapTo(hashSetOf()) { it.id })
            .withTrialOriginContext(db)
    }

    internal suspend fun expectedBranchLeafForSnapshot(snap: SendSnapshotEntity): String? {
        return if (snap.previousRunId != null) {
            resultLeafOf(snap.conversationId, snap.previousRunId) ?: snap.expectedLeaf
        } else {
            snap.expectedLeaf
        }
    }

    suspend fun markConsumed(id: String) {
        db.sendSnapshotDao().updateStatusIfNotCancelled(id, SendSnapshotStatuses.CONSUMED, null, now())
    }

    suspend fun markCancelled(id: String) {
        db.sendSnapshotDao().updateStatus(id, SendSnapshotStatuses.CANCELLED, null, now())
    }

    suspend fun markPaused(id: String, reason: String) {
        db.sendSnapshotDao().updateStatusIfNotCancelled(id, SendSnapshotStatuses.PAUSED, reason, now())
    }

    suspend fun requeue(id: String, reason: String? = null) {
        db.sendSnapshotDao().updateStatusIfNotCancelled(id, SendSnapshotStatuses.QUEUED, reason, now())
    }

    suspend fun removeFromQueue(snapshotId: String) = withContext(Dispatchers.IO) {
        db.withTransaction {
            db.queuedSendDao().deleteBySnapshot(snapshotId)
            markCancelled(snapshotId)
        }
    }

    suspend fun dequeueOnly(snapshotId: String) = withContext(Dispatchers.IO) {
        db.queuedSendDao().deleteBySnapshot(snapshotId)
    }

    suspend fun pauseQueuedForConversation(conversationId: String, reason: String) = withContext(Dispatchers.IO) {
        val rows = db.queuedSendDao().getByConversation(conversationId)
        for (q in rows) {
            db.sendSnapshotDao().updateStatusFrom(
                q.snapshotId, SendSnapshotStatuses.PAUSED, reason, now(),
                listOf(SendSnapshotStatuses.QUEUED, SendSnapshotStatuses.PAUSED),
            )
        }
    }

    private suspend fun resultLeafOf(conversationId: String, runId: String): String? =
        db.messageDao().getByConversation(conversationId)
            .filter {
                it.runId == runId && it.role == MessageRoles.ASSISTANT &&
                    it.status == "COMPLETED" && decodeToolCalls(it.toolCallsJson).isEmpty()
            }
            .maxByOrNull { it.createdAt }
            ?.id

    private fun normalizedBaseUrl(raw: String): String =
        runCatching { ProviderBaseUrlValidator.normalize(raw) }.getOrElse { raw.trim().trimEnd('/') + "/" }

    private fun estimateTokens(plan: TurnPlan): Long =
        (plan.selected.sumOf { it.content.length } / 3L) + plan.selectedFiles.size * 256L
}
