package com.example.dalyoko.extension

import com.example.dalyoko.data.local.AttachmentEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.ExecutionPolicy
import com.example.dalyoko.harness.SkillMeta
import com.example.dalyoko.harness.ToolRisk
import com.example.dalyoko.harness.planTurn
import com.example.dalyoko.ui.chat.SlashCommandCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionPromptPlannerAndSlashJvmTest {
    private val item = ExtensionItem(
        id = "dalyoko.handoff",
        version = "1.0.0",
        minHostApi = 1,
        kind = "prompt",
        title = "项目交接",
        author = "DALЁKO",
        category = "整理",
        command = "dk-handoff",
        description = "整理进度说明",
        body = "请列出已确认决定、未完成事项和待核实信息。",
        exampleArgs = "只交接手机端",
    )

    @Test
    fun slashCatalogSeparatesExtensionsFromBuiltinsAndUserSkills() {
        assertTrue(SlashCommandCatalog.matching("/dk", emptyList()).isEmpty())
        assertNull(SlashCommandCatalog.parse("/dk-handoff x", emptyList()))

        val ext = listOf(item)
        val m = SlashCommandCatalog.matching("/dk", emptyList(), ext)
        assertEquals(1, m.size)
        assertEquals("dk-handoff", m[0].name)
        assertEquals("dalyoko.handoff", m[0].extensionId)
        assertNull(m[0].skillName)
        assertTrue(m[0].label.contains("模板"))

        val parsed = SlashCommandCatalog.parse("/DK-HANDOFF 只整理已确认的决定", emptyList(), ext)
        assertNotNull(parsed)
        assertEquals("dalyoko.handoff", parsed!!.first.extensionId)
        assertEquals("只整理已确认的决定", parsed.second)

        // Ordinary non-slash and non-extension input untouched
        assertTrue(SlashCommandCatalog.matching("普通聊天 /dk-handoff", emptyList(), ext).isEmpty())

        // Existing workspace user skill with same command must win, never be taken over by extension
        val userSkill = listOf(SkillMeta("dk-handoff", "用户自己的工作区技能"))
        val mSkill = SlashCommandCatalog.matching("/dk", userSkill, ext)
        assertEquals(1, mSkill.size)
        assertEquals("dk-handoff", mSkill[0].skillName)
        assertNull(mSkill[0].extensionId)
        assertEquals("技能 · dk-handoff", mSkill[0].label)
        val pSkill = SlashCommandCatalog.parse("/dk-handoff 用旧技能", userSkill, ext)
        assertNotNull(pSkill)
        assertEquals("dk-handoff", pSkill!!.first.skillName)
        assertNull(pSkill.first.extensionId)

        // Built-in command untouched
        assertEquals("compact", SlashCommandCatalog.parse("/compact focus", emptyList(), ext)!!.first.name)
    }

    @Test
    fun reservedMarketInputDetectionBoundaries() {
        assertTrue(isReservedMarketInput("/dk-handoff 参数"))
        assertTrue(isReservedMarketInput("  /dk-"))
        assertTrue(isReservedMarketInput("/DK-STUDY"))
        assertTrue(isReservedMarketInput("/dk-check\n多行参数"))

        assertFalse(isReservedMarketInput("/compact"))
        assertFalse(isReservedMarketInput("/chem-lab"))
        assertFalse(isReservedMarketInput("普通文字 /dk-handoff"))
        assertFalse(isReservedMarketInput("dk-handoff 没有斜杠"))
        assertFalse(isReservedMarketInput("/"))

        val head = parseMarketCommandHead("/DK-HANDOFF  只交接手机端  ")
        assertEquals("dk-handoff" to "只交接手机端", head)
    }

    @Test
    fun renderPromptUsesFixedSeparatorWithoutEvaluatingNestedSyntax() {
        val trickyArgs = "只交接手机端，字面量 " + "${'$'}{body}" + " 与 " + "${'$'}name 保留"
        val out = renderExtensionPrompt(item, trickyArgs)
        val bodyCount = out.split(item.body).size - 1
        val argsCount = out.split(trickyArgs).size - 1
        assertEquals("正文必须原样完整出现且只出现一次", 1, bodyCount)
        assertEquals("参数必须原样出现且只求值零次（模板符号不展开）", 1, argsCount)
        assertTrue(out.contains("<extension_template id=\"dalyoko.handoff\" version=\"1.0.0\">"))
        assertTrue(out.indexOf(item.body) < out.indexOf(trickyArgs))

        val noArgs = renderExtensionPrompt(item, "   ")
        assertTrue(noArgs.endsWith(item.body.trim()) || noArgs.endsWith("</extension_template>"))
        assertFalse(noArgs.contains("用户补充要求"))
    }

    @Test
    fun turnPlanCappingForcesChatCeilingZeroToolsAndZeroFiles() {
        val conv = com.example.dalyoko.data.local.ConversationEntity(
            id = "c-cap", title = "测试", modelId = "deepseek-chat", createdAt = 1L, updatedAt = 2L, currentLeafId = "a0",
        )
        val history = listOf(
            MessageEntity(id = "m0", conversationId = "c-cap", parentId = null, role = MessageRoles.USER, content = "旧问题", createdAt = 1L),
            MessageEntity(id = "a0", conversationId = "c-cap", parentId = "m0", role = MessageRoles.ASSISTANT, content = "旧回答", createdAt = 2L),
        )
        val files = listOf(
            AttachmentEntity(
                id = "att0", conversationId = "c-cap", messageId = "m0", fileId = "f0", fileName = "secret.pdf",
                mimeType = "application/pdf", sizeBytes = 100L, localPath = "/nonexistent/secret.pdf", createdAt = 1L,
            ),
        )
        val base = planTurn(
            id = "c-cap", conversation = conv, all = history, attachments = files,
            text = renderExtensionPrompt(item, "交接重点"), drafts = emptyList(), model = "deepseek-chat",
            thinking = "auto", taskMode = true, permissionMode = AgentPermissionMode.AUTO_EDIT, providerProfileId = "deepseek",
        )
        // Base plan in AUTO_EDIT task mode would have tools enabled; extension plan must cap everything
        val capped = toExtensionTurnPlan(base)
        assertFalse(capped.taskMode)
        assertEquals(AgentPermissionMode.CHAT, capped.permissionMode)
        assertEquals(AgentPermissionMode.CHAT, capped.permissionCeiling)
        assertEquals(emptySet<String>(), capped.toolWhitelist)
        assertFalse(capped.includeFiles)
        assertTrue("即使历史会话存在附件也不得把附件带进模板发送", capped.selectedFiles.isEmpty())
        assertEquals("task:user:${capped.user.id}", capped.budgetPoolKey)
        assertEquals(renderExtensionPrompt(item, "交接重点"), capped.user.content)
        assertEquals(conv.currentLeafId, capped.expectedLeaf)

        val policy = ExecutionPolicy(
            requestedMode = capped.permissionMode,
            taskMode = capped.taskMode,
            permissionCeiling = capped.permissionCeiling,
        )
        assertFalse(policy.systemPromptAllowed())
        assertTrue(policy.visibleToolNames(emptyList()).isEmpty())
        for (risk in ToolRisk.values()) {
            assertFalse("CHAT + ceiling CHAT 下任何风险工具都不得暴露: $risk", policy.isToolExposed("files_write", risk))
        }
    }

    private fun samplePrepared(): PreparedPrompt = PreparedPrompt(
        extensionId = item.id, command = item.command, version = item.version, bodySha256 = item.bodySha256, minHostApi = 1,
        environment = "real", demoMode = false, workspaceKey = "/ws/a",
        conversationId = "c1", branchLeafId = "leaf-1",
        providerProfileId = "deepseek", model = "deepseek-chat",
        originalDraft = "/dk-handoff 只交接手机端", args = "只交接手机端",
        expandedText = renderExtensionPrompt(item, "只交接手机端"),
        originalDraftWasMarketCommand = true, createdAtMs = 12345L,
    )

    private fun matchingContext(p: PreparedPrompt) = ExtensionPromptSnapshotContext(
        extensionExists = true, currentVersion = p.version, currentBodySha256 = p.bodySha256, currentMinHostApi = p.minHostApi,
        extensionEnabledEffective = true, stateReason = null,
        environment = p.environment, demoMode = p.demoMode, workspaceKey = p.workspaceKey,
        conversationId = p.conversationId, branchLeafId = p.branchLeafId,
        providerProfileId = p.providerProfileId, model = p.model,
        draftNow = p.originalDraft, stagedAttachmentCount = 0, busyOrRunning = false,
    )

    @Test
    fun preparedPromptInvalidatesOnEveryBoundaryChange() {
        val p = samplePrepared()
        val okCtx = matchingContext(p)
        assertNull(extensionPreviewInvalidReason(p, okCtx))

        val mutations = listOf<Pair<String, ExtensionPromptSnapshotContext>>(
            "扩展不存在" to okCtx.copy(extensionExists = false),
            "扩展停用" to okCtx.copy(extensionEnabledEffective = false),
            "版本变化" to okCtx.copy(currentVersion = "1.0.1"),
            "正文摘要变化" to okCtx.copy(currentBodySha256 = sha256HexUtf8("改过的正文")),
            "兼容要求变化" to okCtx.copy(currentMinHostApi = 2),
            "环境切换" to okCtx.copy(environment = "demo", demoMode = true),
            "demo标志切换" to okCtx.copy(demoMode = true),
            "工作区切换" to okCtx.copy(workspaceKey = "/ws/b"),
            "会话切换" to okCtx.copy(conversationId = "c2"),
            "分支叶切换" to okCtx.copy(branchLeafId = "leaf-2"),
            "服务商切换" to okCtx.copy(providerProfileId = "other-profile"),
            "模型切换" to okCtx.copy(model = "deepseek-reasoner"),
            "新增附件" to okCtx.copy(stagedAttachmentCount = 1),
            "输入草稿改变" to okCtx.copy(draftNow = p.originalDraft + " 改一个字"),
            "运行中任务" to okCtx.copy(busyOrRunning = true),
        )
        for ((label, ctx) in mutations) {
            val reason = extensionPreviewInvalidReason(p, ctx)
            assertNotNull("场景【$label】必须使旧预览失效，实际未失效", reason)
            assertTrue("场景【$label】失效原因需可读非空", reason!!.isNotBlank())
        }
    }

    @Test
    fun budgetPreflightMatchesReservePermitThresholdSemantics() {
        // Normal affordable
        assertTrue(evaluateExtensionBudget(10_000L, true, 1_000_000L, 2_000_000L, 0, 20, false).allowed)
        // inputUpper == available -> reject (matches BudgetGate inputUpper >= available)
        val eq = evaluateExtensionBudget(1_000L, true, 1_000L, 5_000L, 0, 20, false)
        assertFalse(eq.allowed)
        assertNotNull(eq.reason)
        // inputUpper > available -> reject
        assertFalse(evaluateExtensionBudget(1_001L, true, 1_000L, 5_000L, 0, 20, false).allowed)
        // pool or daily exhausted -> reject
        assertFalse(evaluateExtensionBudget(10L, true, 0L, 5_000L, 0, 20, false).allowed)
        assertFalse(evaluateExtensionBudget(10L, true, 5_000L, 0L, 0, 20, false).allowed)
        // max requests reached -> reject
        assertFalse(evaluateExtensionBudget(10L, true, 5_000L, 5_000L, 20, 20, false).allowed)
        // strict unpriced -> reject; non-strict unpriced -> allowed (consistent with BudgetGate)
        assertFalse(evaluateExtensionBudget(null, false, 5_000L, 5_000L, 0, 20, true).allowed)
        assertTrue(evaluateExtensionBudget(null, false, 5_000L, 5_000L, 0, 20, false).allowed)
    }
}
