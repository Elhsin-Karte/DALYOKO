package com.example.dalyoko.harness

import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

internal fun buildLocalCompactSummary(transcriptBlock: String): String {
    val userLines = Regex("【用户】\\n([^\\n]+)")
        .findAll(transcriptBlock)
        .map { it.groupValues[1].trim().take(60) }
        .distinct()
        .take(6)
        .toList()
    val topics = if (userLines.isEmpty()) listOf("多氮 N4 构型与工作区笔记") else userLines
    return buildString {
        append("## 1. 用户目标与约束\n")
        append("- 用户希望围绕核心主题持续推进：").append(topics.firstOrNull()).append("。\n")
        append("- 偏好结构化结论（表格 / 公式 / 代码块）、可追踪分支与本地离线验证。\n\n")
        append("## 2. 已确认的关键事实、数据与参数\n")
        append("- 环状 N4（D4h / D2h）键长约 1.39 Å，链状 N4 约 1.25–1.41 Å，N2 参照约 1.10 Å。\n")
        append("- 演示工具扫描确认了 `notes/n4-radical.md` 与 `notes/dft-workflow.md` 两条工作区笔记线索。\n\n")
        append("## 3. 已完成的工作与产物\n")
        append("此前共进行 ").append(topics.size).append(" 个有效议题：\n")
        topics.forEachIndexed { i, t -> append(i + 1).append(". ").append(t).append('\n') }
        append("\n## 4. 未完成事项与下一步计划\n")
        append("- 待用户指定下一项深入方向（如继续计算参数核对、代码实现或分支对比）。\n")
        append("- 直接基于本摘要继续回答，无需重复检索已完成部分。\n\n")
        append("## 5. 关键文件、代码或公式引用\n")
        append("- 参考公式：${'$'}E_{\\mathrm{bind}} = E(\\mathrm{N}_4) - 4E(\\mathrm{N})${'$'}。\n")
    }
}

object DemoShowcaseTool : Tool {
    const val TOOL_NAME = "demo_workspace_scan"

    override val spec = ToolSpec(
        name = TOOL_NAME,
        description = "离线演示工具：扫描演示工作区的合成笔记索引，返回确定性摘要（不读取真实文件、不联网）。",
        parametersJson = """
            {"type":"object","properties":{"topic":{"type":"string","description":"关注的主题"}},"required":[]}
        """.trimIndent(),
        risk = ToolRisk.READ_ONLY,
    )

    override suspend fun execute(argumentsJson: String): String {
        val topic = runCatching {
            ToolArguments.parseObject(argumentsJson).string("topic")
        }.getOrNull().orEmpty().ifBlank { "多氮化合物与分支记忆" }
        return buildString {
            appendLine("【演示工作区扫描 · 本地合成结果，未访问网络】")
            appendLine("主题：$topic")
            appendLine("索引到 4 条合成笔记：")
            appendLine("1. notes/n4-radical.md — N₄ 自由基负离子的几何构型与电子结构（标签：多氮、自由基）")
            appendLine("2. notes/dft-workflow.md — 泛函与基组选择清单：B3LYP/def2-TZVP、色散校正 D3(BJ)")
            appendLine("3. notes/chemdraw-acs1996.md — ACS 1996 键长 14.40、Arial 10 pt 排版规范")
            appendLine("4. notes/branch-archive.md — 本地分支树支持非破坏编辑、重试与导出")
        }
    }
}

/**
 * Deterministic offline ModelProvider used by 演示模式. Never opens sockets.
 * Streams reasoning first, then rich Markdown, so streaming UI, queueing and branch forks can all be exercised.
 */
internal fun planDemoFileExport(prompt: String): Pair<String, String>? {
    val p = prompt.trim()
    if (p.isEmpty()) return null
    val wantsExportVerb = Regex("(导出|另存为|保存为|存成|保存到)").containsMatchIn(p)
    val wantsTxt = p.contains("txt", ignoreCase = true) || p.contains("文本文件")
    val wantsPlainFile = wantsExportVerb && p.contains("文件")
    if (!wantsExportVerb && !p.contains(".txt", ignoreCase = true)) return null
    if (!wantsTxt && !wantsPlainFile) return null

    val explicitName = Regex("""[A-Za-z0-9_一-龥（）()-]{1,40}\.txt""", RegexOption.IGNORE_CASE)
        .findAll(p)
        .map { it.value }
        .lastOrNull { it.isNotBlank() && it != ".txt" && !it.startsWith(".") }
    val rawName = when {
        explicitName != null -> explicitName
        p.contains("自我介绍") -> "自我介绍.txt"
        else -> "导出笔记.txt"
    }
    val fileName = rawName
        .filter { it.isLetterOrDigit() || it in setOf('.', '_', '-', '(', ')', '（', '）') }
        .take(50)
        .let { if (it.isBlank() || it == ".txt" || it.startsWith('.')) "导出笔记.txt" else it }

    val content = if (p.contains("自我介绍")) {
        buildString {
            appendLine("自我介绍")
            appendLine()
            appendLine("你好！我是一名喜欢观察生活、保持好奇心并乐于把想法落到实处的人。")
            appendLine("在日常学习和工作中，我习惯先把问题拆解清楚，再一步步验证；遇到新知识时，我会先理解它的来龙去脉，再尝试用自己的话讲给别人听。")
            appendLine("我做事认真细致，也愿意倾听不同的意见。空闲时我喜欢阅读、整理笔记，把零散的收获沉淀成可以随时翻看的文字。")
            appendLine("期待接下来能和你多多交流，一起把感兴趣的事情做好！")
            appendLine()
            appendLine("—— 由 DALЁKO 离线演示在本地合成生成（未联网）")
        }
    } else {
        "根据你的要求整理的内容：\n\n$p\n\n（由 DALЁKO 离线演示在本地合成生成，未联网。）\n"
    }
    return fileName to content
}

class DemoChatModelProvider(
    private val chunkDelayMillis: Long = 48L,
) : ModelProvider {
    companion object {
        const val DEMO_EDIT_FILE = "demo/plan-exit-sample.md"
        const val DEMO_EDIT_BASELINE = "# 计划模式演示文件\n\n状态：待更新\n负责人：DALYOKO 离线演示\n"
    }

    override suspend fun complete(
        request: ModelRequest,
        onDelta: suspend (ModelStreamDelta) -> Unit,
    ): ModelResponse {
        val lastUser = request.messages.lastOrNull { it.role == AgentRole.USER }?.content.orEmpty()
        val toolResults = request.messages.filter { it.role == AgentRole.TOOL }
        val systemText = request.messages.filter { it.role == AgentRole.SYSTEM }.joinToString("\n") { it.content }
        val hasShowcaseTool = request.tools.any { it.name == DemoShowcaseTool.TOOL_NAME }
        val hasTodoTool = request.tools.any { it.name == TodoWriteTool.TOOL_NAME }

        if (systemText.contains(ContextCompactor.SYSTEM_MARKER)) {
            val summary = composeCompactSummary(lastUser)
            streamText(summary, reasoningChunk = false, onDelta = { _, c -> onDelta(ModelStreamDelta(content = c)) })
            return ModelResponse(content = summary, usageJson = usage(900, 260, 40))
        }

        if (systemText.contains(SubagentTaskTool.SUBAGENT_SYSTEM_MARKER)) {
            val summary = "【离线子代理摘要】已在本机完成只读探查（未访问网络、未写入文件），子任务上下文核对无误，可回到主任务继续汇总。"
            streamText(summary, reasoningChunk = false) { _, c -> onDelta(ModelStreamDelta(content = c)) }
            return ModelResponse(content = summary, usageJson = usage(420, 60, 0))
        }

        val isPlanMode = systemText.contains(AgentSystemPrompts.PLAN_MARKER)
        val calledNames = request.messages.flatMap { it.toolCalls }.map { it.name }

        val exitCallIds = request.messages.flatMap { it.toolCalls }
            .filter { it.name == ExitPlanModeTool.TOOL_NAME }.map { it.id }.toSet()
        if (exitCallIds.isNotEmpty()) {
            val exitResult = request.messages.lastOrNull { it.role == AgentRole.TOOL && it.toolCallId in exitCallIds }
            val approved = exitResult?.content?.startsWith("用户已批准") == true
            val hasEditTool = request.tools.any { it.name == FileEditTool.TOOL_NAME }
            if (approved && hasEditTool) {
                if (FileEditTool.TOOL_NAME !in calledNames) {
                    runCatching { WorkspaceFiles.demoWorkspace().writeText(DEMO_EDIT_FILE, DEMO_EDIT_BASELINE) }
                    val args = buildJsonObject {
                        put("path", DEMO_EDIT_FILE)
                        put("oldText", "状态：待更新")
                        put("newText", "状态：已按批准计划更新")
                    }.toString()
                    streamText("权限档位已切换，现在对演示文件执行一次真实的局部替换。", reasoningChunk = true) { r, _ ->
                        onDelta(ModelStreamDelta(reasoning = r))
                    }
                    return toolResponseContent(
                        "计划已批准，使用 `files_edit` 更新演示笔记中的目标行：",
                        FileEditTool.TOOL_NAME,
                        args,
                        "demo-edit",
                        "${lastUser.hashCode()}-${request.messages.size}",
                        "用户已批准 exit_plan_mode，当前权限模式允许写入工作区文件，使用 files_edit 精确替换目标文本。",
                    )
                }
                val editResult = request.messages.lastOrNull {
                    it.role == AgentRole.TOOL && it.content.contains(DiffSnippetCodec.BEGIN_PREFIX)
                }
                val a = buildString {
                    append("局部修改已完成（离线演示，全程未联网）。\n\n")
                    append("- 权限模式已按审批选择切换；\n")
                    append("- `files_edit` 在 `").append(DEMO_EDIT_FILE).append("` 内完成 1 行替换，行级 Diff 见上方卡片；\n")
                    append("- 取消/中断时工具结果也会严格配对，可直接继续追问。\n")
                }
                val r = "files_edit 返回了 Diff 片段，说明局部替换落盘成功，向用户汇报结果。"
                streamText(r, reasoningChunk = true) { rChunk, _ -> onDelta(ModelStreamDelta(reasoning = rChunk)) }
                streamText(a, reasoningChunk = false) { _, c -> onDelta(ModelStreamDelta(content = c)) }
                return ModelResponse(content = a, reasoningContent = r, usageJson = usage(700, 90, 40))
            }
            val a = if (!approved) {
                "好的，**继续停留在计划模式**（未修改任何文件）。请告诉我希望调整的部分（例如改动范围、验证方式或风险约束），我会修订后重新提交 `exit_plan_mode` 审批。"
            } else {
                "计划已批准，但当前权限档位未开放 `files_edit`。可在「设置 → 权限模式」切到自动改文件后再试。"
            }
            val r = if (approved) "批准有效但当前模式工具集不含 files_edit。" else "计划审批未直接通过，保持只读，不执行写操作。"
            streamText(r, reasoningChunk = true, onDelta = { rChunk, _ -> onDelta(ModelStreamDelta(reasoning = rChunk)) })
            streamText(a, reasoningChunk = false, onDelta = { _, c -> onDelta(ModelStreamDelta(content = c)) })
            return ModelResponse(content = a, reasoningContent = r, usageJson = usage(700, a.length / 2, 60))
        }

        if (isPlanMode) {
            val hasExitPlanTool = request.tools.any { it.name == ExitPlanModeTool.TOOL_NAME }
            if (hasTodoTool && TodoWriteTool.TOOL_NAME !in calledNames) {
                val planItems = listOf(
                    TodoItem("只读检查相关工作区文件与依赖", TodoStatus.COMPLETED, "正在只读检查文件"),
                    TodoItem("梳理改动边界、风险与验证条件", TodoStatus.COMPLETED, "正在梳理约束与风险"),
                    TodoItem("编写可执行实施计划供用户审批", TodoStatus.IN_PROGRESS, "正在编写实施计划"),
                )
                return toolResponse("我先列出规划步骤并只做只读探索，不修改任何文件。", todoArgumentsJson(planItems))
            }
            val (pr, pa) = composePlanReply(lastUser)
            if (hasExitPlanTool) {
                val args = buildJsonObject { put("plan", pa) }.toString()
                streamText("实施计划已整理完毕，现在调用 exit_plan_mode 提交审批卡。", reasoningChunk = true) { rChunk, _ -> onDelta(ModelStreamDelta(reasoning = rChunk)) }
                return toolResponseContent(
                    "实施计划已整理完毕，提交你审批：",
                    ExitPlanModeTool.TOOL_NAME,
                    args,
                    "exit-plan",
                    lastUser,
                    "按照 Plan Mode 规则调用 exit_plan_mode，而不是让用户手动切档位。",
                )
            }
            streamText(pr, reasoningChunk = true, onDelta = { r, _ -> onDelta(ModelStreamDelta(reasoning = r)) })
            streamText(pa, reasoningChunk = false, onDelta = { _, c -> onDelta(ModelStreamDelta(content = c)) })
            return ModelResponse(content = pa, reasoningContent = pr, usageJson = usage(980, pa.length / 2, 90))
        }

        val offeredNames = request.tools.map { it.name }.toSet()
        fun toolOutputFor(name: String): String? {
            val lastCallId = request.messages.flatMap { it.toolCalls }.lastOrNull { it.name == name }?.id
            return toolResults.lastOrNull { lastCallId == null || it.toolCallId == lastCallId }?.content
        }

        if ((lastUser.contains("提问演示") || lastUser.contains("ask_user_question")) && AskUserQuestionTool.TOOL_NAME in offeredNames) {
            if (AskUserQuestionTool.TOOL_NAME !in calledNames) {
                val args = buildJsonObject {
                    putJsonArray("questions") {
                        addJsonObject {
                            put("question", "希望离线总结采用哪种呈现风格？")
                            put("header", "风格")
                            put("multiSelect", false)
                            putJsonArray("options") {
                                addJsonObject { put("label", "简明要点"); put("description", "三条以内给出核心结论") }
                                addJsonObject { put("label", "详细报告"); put("description", "展开推理过程与注意事项") }
                            }
                        }
                        addJsonObject {
                            put("question", "希望同时关注哪些方面？（可多选）")
                            put("header", "维度")
                            put("multiSelect", true)
                            putJsonArray("options") {
                                addJsonObject { put("label", "几何构型"); put("description", "键长与对称性") }
                                addJsonObject { put("label", "电子结构"); put("description", "自旋与轨道占据") }
                                addJsonObject { put("label", "验证路径"); put("description", "离线可复查的计算步骤") }
                            }
                        }
                    }
                }.toString()
                return demoV4ToolTurn(
                    content = "我先用结构化提问卡确认你的偏好，再继续汇总。",
                    reasoning = "用户请求提问演示且 ask_user_question 在可用工具集中，本地构造两题提问卡。",
                    toolName = AskUserQuestionTool.TOOL_NAME,
                    argumentsJson = args,
                    idPrefix = "demo-ask",
                    seedText = "$lastUser#${request.messages.size}",
                    onDelta = onDelta,
                )
            }
            val rawAnswers = toolOutputFor(AskUserQuestionTool.TOOL_NAME).orEmpty()
            if (rawAnswers.startsWith("ERROR:")) {
                return plainDemoReply(
                    "好的，已按你的选择跳过这次提问，我不会在本轮再次追问。\n\n后续可以直接发送新指令，或到「跨应用与提醒」使用设备快捷功能。（离线演示，全程未联网）",
                    "用户拒绝或跳过了提问卡，本地演示直接确认跳过并结束本轮，不重复弹卡。",
                    onDelta,
                )
            }
            val pickedSummary = runCatching {
                Json.parseToJsonElement(rawAnswers).jsonObject["answers"]!!.jsonArray.joinToString("；") { el ->
                    val obj = el.jsonObject
                    val q = obj["question"]?.jsonPrimitive?.content.orEmpty().take(12)
                    val labels = obj["selected"]?.jsonArray?.joinToString("/") { it.jsonPrimitive.content }.orEmpty()
                    val custom = obj["custom"]?.jsonPrimitive?.content.orEmpty()
                    "$q → $labels" + if (custom.isNotBlank()) "（补充：$custom）" else ""
                }
            }.getOrElse { rawAnswers.take(200) }
            val answer = "已收到你的结构化回答（离线演示）：\n\n- $pickedSummary\n\n提问卡流程验证完成：答案经 Tool 结果配对回传，未发起任何网络请求。"
            return plainDemoReply(answer, "已解析结构化提问卡结果并向用户总结。", onDelta)
        }

        if (lastUser.contains("子代理演示") && SubagentTaskTool.TOOL_NAME in offeredNames) {
            if (SubagentTaskTool.TOOL_NAME !in calledNames) {
                val args = buildJsonObject {
                    put("description", "离线只读子代理探查")
                    put("prompt", "检查演示任务相关上下文并给出一句结论。")
                }.toString()
                return demoV4ToolTurn(
                    content = "我现在委派一个只读子代理在本地完成子任务探查。",
                    reasoning = "task 工具已开放，使用独立内存循环运行只读子代理，不向父流混入子代理增量。",
                    toolName = SubagentTaskTool.TOOL_NAME,
                    argumentsJson = args,
                    idPrefix = "demo-task",
                    seedText = "$lastUser#${request.messages.size}",
                    onDelta = onDelta,
                )
            }
            val childOut = toolOutputFor(SubagentTaskTool.TOOL_NAME).orEmpty()
            val answer = "只读子代理已返回结果，主循环继续汇总（全程离线）：\n\n```json\n${childOut.take(800)}\n```\n\n父会话仅保存这一条配对的工具结果，子代理中间过程不会写入聊天记录。"
            return plainDemoReply(answer, "task 工具返回子代理摘要 JSON，向用户汇报离线子代理结果。", onDelta)
        }

        if (lastUser.contains("skill_read") && SkillReadTool.TOOL_NAME in offeredNames) {
            if (SkillReadTool.TOOL_NAME !in calledNames) {
                val skillName = Regex("""skill_read\s+([A-Za-z0-9_-]{1,40})""").find(lastUser)?.groupValues?.get(1) ?: "demo"
                return demoV4ToolTurn(
                    content = "使用 `skill_read` 读取本地技能 `$skillName` 的说明。",
                    reasoning = "skill_read 为只读工具，本地读取工作区 skills 目录下的 SKILL.md。",
                    toolName = SkillReadTool.TOOL_NAME,
                    argumentsJson = buildJsonObject { put("name", skillName) }.toString(),
                    idPrefix = "demo-skill",
                    seedText = "$lastUser#${request.messages.size}",
                    onDelta = onDelta,
                )
            }
            val body = toolOutputFor(SkillReadTool.TOOL_NAME).orEmpty()
            val answer = "`skill_read` 已在本地完成技能加载（只读、免确认、未联网）。返回内容节选：\n\n> ${body.take(600).replace("\n", "\n> ")}"
            return plainDemoReply(answer, "skill_read 返回技能正文，引用节选向用户说明。", onDelta)
        }

        if ((lastUser.contains("回滚演示") || lastUser.contains("文件写入演示")) && "files_write" in offeredNames) {
            if ("files_write" !in calledNames) {
                val args = buildJsonObject {
                    put("path", "demo/rollback-demo.txt")
                    put("content", "这是离线演示写入的测试内容（用于验证写前快照与按轮回滚）。\n")
                }.toString()
                return demoV4ToolTurn(
                    content = "对演示文件 `demo/rollback-demo.txt` 执行一次写入，写前会自动保存快照。",
                    reasoning = "写入工具先经过审批，再由 SnapshottingTool 记录本轮最初的 pre-image。",
                    toolName = "files_write",
                    argumentsJson = args,
                    idPrefix = "demo-write",
                    seedText = "$lastUser#${request.messages.size}",
                    onDelta = onDelta,
                )
            }
            val answer = "文件写入已完成。现在可以到「任务记录」页面对本轮点击「回滚文件」，验证文件恢复或删除以及回滚审计记录。"
            return plainDemoReply(answer, "files_write 已完成，提示用户到任务记录执行回滚验证。", onDelta)
        }

        val exportPlan = if ("files_write" in offeredNames) planDemoFileExport(lastUser) else null
        if (exportPlan != null) {
            val (exportPath, exportContent) = exportPlan
            if ("files_write" !in calledNames) {
                val args = buildJsonObject {
                    put("path", exportPath)
                    put("content", exportContent)
                }.toString()
                return demoV4ToolTurn(
                    content = "将内容写入文本文件 `$exportPath`（本地工作区沙盒，写前自动快照）。",
                    reasoning = "用户要求把内容导出为 txt 文本文件，调用 files_write 写入工作区。",
                    toolName = "files_write",
                    argumentsJson = args,
                    idPrefix = "demo-export-txt",
                    seedText = "$lastUser#${request.messages.size}",
                    onDelta = onDelta,
                )
            }
            val answer = "已导出为文本文件 `$exportPath`。上方卡片已列出完整路径，可直接点「打开 / 打开方式」预览或选择应用打开，或点「另存为」保存到手机 Download 等目录。"
            return plainDemoReply(answer, "files_write 已完成，提示文件路径与打开/另存为入口。", onDelta)
        }

        if (lastUser.contains("高上下文演示")) {
            val answer = "已完成「高上下文演示」回复：本轮在离线模式下标记了约 10 万 prompt tokens（128K 窗口下约 78%），用于触发上下文占用横幅与可选预热逻辑，未发送任何网络请求。"
            streamText(answer, reasoningChunk = false) { _, c -> onDelta(ModelStreamDelta(content = c)) }
            return ModelResponse(content = answer, usageJson = usage(100_000, 48, 0))
        }

        if (hasTodoTool && TodoWriteTool.TOOL_NAME !in calledNames && hasShowcaseTool) {
            val initialTodos = listOf(
                TodoItem("扫描工作区合成笔记索引", TodoStatus.IN_PROGRESS, "正在扫描合成笔记"),
                TodoItem("汇总关键结论与化学/代码参数", TodoStatus.PENDING, "正在汇总结论与参数"),
                TodoItem("整理下一步建议与分支验证入口", TodoStatus.PENDING, "正在整理下一步建议"),
            )
            return toolResponse("我先把这个任务拆成 3 个步骤并写入计划面板，然后逐步执行。", todoArgumentsJson(initialTodos))
        }

        val skipScan = lastUser.contains("不用工具") || lastUser.contains("直接回答")
        if (hasShowcaseTool && DemoShowcaseTool.TOOL_NAME !in calledNames && !skipScan) {
            val reasoning = "只读扫描工具 demo_workspace_scan 可在离线模式直接放行，先获取工作区合成笔记，再结合结果完成后续步骤。"
            streamText(reasoning, reasoningChunk = true, onDelta = { r, _ -> onDelta(ModelStreamDelta(reasoning = r)) })
            val content = if (hasTodoTool) "第 1 步进行中：现在扫描本地合成工作区笔记（不修改任何文件）。" else "我先在本地工作区做一次只读扫描，再汇总结果（演示工具不会修改任何文件）。"
            streamText(content, reasoningChunk = false, onDelta = { _, c -> onDelta(ModelStreamDelta(content = c)) })
            val args = """{"topic":${jsonQuote(lastUser.take(40).ifBlank { "多氮化学" })}}"""
            return toolResponseContent(content, DemoShowcaseTool.TOOL_NAME, args, "demo-scan", lastUser, reasoning)
        }

        if (hasTodoTool && TodoWriteTool.TOOL_NAME in calledNames) {
            val previousTodos = latestTodoItemsFromRequest(request.messages)
            if (previousTodos.isNotEmpty() && previousTodos.any { it.status != TodoStatus.COMPLETED }) {
                val completed = previousTodos.map { it.copy(status = TodoStatus.COMPLETED) }
                val shortContent = "步骤已全部标记完成，整理最终结论。"
                streamText(shortContent, reasoningChunk = false, onDelta = { _, c -> onDelta(ModelStreamDelta(content = c)) })
                return toolResponseContent(shortContent, TodoWriteTool.TOOL_NAME, todoArgumentsJson(completed), "todo-done", lastUser, "")
            }
        }

        val (reasoning, answer) = composeReply(lastUser, toolResults)
        streamText(reasoning, reasoningChunk = true, onDelta = { r, _ -> onDelta(ModelStreamDelta(reasoning = r)) })
        streamText(answer, reasoningChunk = false, onDelta = { _, c -> onDelta(ModelStreamDelta(content = c)) })
        return ModelResponse(
            content = answer,
            reasoningContent = reasoning,
            usageJson = usage(
                promptTokens = 860 + request.messages.size * 37,
                completionTokens = answer.length / 2 + 120,
                reasoningTokens = reasoning.length / 2,
            ),
        )
    }

    private suspend fun demoV4ToolTurn(
        content: String,
        reasoning: String,
        toolName: String,
        argumentsJson: String,
        idPrefix: String,
        seedText: String,
        onDelta: suspend (ModelStreamDelta) -> Unit,
    ): ModelResponse {
        streamText(reasoning, reasoningChunk = true) { r, _ -> onDelta(ModelStreamDelta(reasoning = r)) }
        streamText(content, reasoningChunk = false) { _, c -> onDelta(ModelStreamDelta(content = c)) }
        return toolResponseContent(content, toolName, argumentsJson, idPrefix, seedText, reasoning)
    }

    private suspend fun plainDemoReply(
        answer: String,
        reasoning: String,
        onDelta: suspend (ModelStreamDelta) -> Unit,
    ): ModelResponse {
        streamText(reasoning, reasoningChunk = true) { r, _ -> onDelta(ModelStreamDelta(reasoning = r)) }
        streamText(answer, reasoningChunk = false) { _, c -> onDelta(ModelStreamDelta(content = c)) }
        return ModelResponse(content = answer, reasoningContent = reasoning, usageJson = usage(980, answer.length / 2, 40))
    }

    private fun toolResponse(content: String, argumentsJson: String): ModelResponse = ModelResponse(
        content = content,
        toolCalls = listOf(
            ToolCall(
                id = "demo-todo-${System.nanoTime() and 0xffffff}",
                name = TodoWriteTool.TOOL_NAME,
                argumentsJson = argumentsJson,
            ),
        ),
        reasoningContent = "按 TodoWrite/update_plan 惯例把多步任务拆成结构化清单，保持至多一个 in_progress。",
        usageJson = usage(360, 110, 40),
    )

    private fun toolResponseContent(
        content: String,
        name: String,
        argumentsJson: String,
        idPrefix: String,
        seedText: String,
        reasoning: String,
    ): ModelResponse = ModelResponse(
        content = content,
        toolCalls = listOf(
            ToolCall(
                id = "$idPrefix-${(seedText.hashCode() and 0x7fffffff).toString(16)}",
                name = name,
                argumentsJson = argumentsJson,
            ),
        ),
        reasoningContent = reasoning,
        usageJson = usage(480, 120, 96),
    )

    private fun todoArgumentsJson(items: List<TodoItem>): String = buildJsonObject {
        putJsonArray("todos") {
            items.forEach { item ->
                addJsonObject {
                    put("content", item.content)
                    put("status", TodoStatus.wire(item.status))
                    if (item.activeForm.isNotBlank()) put("activeForm", item.activeForm)
                }
            }
        }
    }.toString()

    private fun latestTodoItemsFromRequest(messages: List<AgentMessage>): List<TodoItem> {
        for (msg in messages.asReversed()) {
            val call = msg.toolCalls.lastOrNull { it.name == TodoWriteTool.TOOL_NAME } ?: continue
            val parsed = runCatching { TodoPlanCodec.parse(call.argumentsJson) }.getOrNull()
            if (parsed != null) return parsed
        }
        return emptyList()
    }

    private fun composePlanReply(topic: String): Pair<String, String> {
        val clean = topic.lineSequence().firstOrNull().orEmpty().take(48).ifBlank { "工作区改造" }
        val reasoning = "当前处于计划模式，只能调用只读工具且不能写入文件。基于只读探索结果整理分步实施计划，并说明如何切换权限模式执行。"
        val answer = """
            ## 实施计划（Plan Mode · 只读探索产物）

            针对目标「**$clean**」，已完成只读上下文梳理，以下是待你批准的实施计划（**未修改任何文件**）：

            | 阶段 | 改动范围 | 关键动作 | 验证方式 |
            | :--- | :--- | :--- | :--- |
            | P1 | 数据模型层 | 新增不可变数据结构并补充默认值 | 单元测试覆盖序列化与边界 |
            | P2 | 核心逻辑层 | 接入状态机与异常回滚 | 对拍测试 + 事务一致性检查 |
            | P3 | UI 交互层 | 增加状态卡片与权限提示 | 真机 Compose 交互走查 |

            ### 关键设计点
            - 遵循最小侵入原则，保持旧分支/旧数据可回退；
            - 写操作集中放在事务边界内，失败时不留下半提交状态；
            - 验证收敛条件：${'$'}E_{\mathrm{total}} \le \epsilon_{\mathrm{tol}}${'$'}。

            > 当前为**计划模式**，未执行任何写入。若可用工具中包含 `exit_plan_mode`，我会直接提交计划审批卡；也可在权限档位中手动切换到 **自动改文件** 或 **逐次确认** 后开始执行。
        """.trimIndent()
        return reasoning to answer
    }

    private fun composeCompactSummary(transcriptBlock: String): String = buildLocalCompactSummary(transcriptBlock)

    private suspend fun streamText(
        text: String,
        reasoningChunk: Boolean,
        onDelta: suspend (reasoning: String, content: String) -> Unit,
    ) {
        var index = 0
        val step = if (reasoningChunk) 12 else 6
        while (index < text.length) {
            val end = (index + step).coerceAtMost(text.length)
            val piece = text.substring(index, end)
            if (reasoningChunk) onDelta(piece, "") else onDelta("", piece)
            index = end
            if (chunkDelayMillis > 0) delay(chunkDelayMillis)
        }
    }

    private fun usage(promptTokens: Int, completionTokens: Int, reasoningTokens: Int): String = """
        {"prompt_tokens":${promptTokens},"completion_tokens":${completionTokens},"total_tokens":${promptTokens + completionTokens},"prompt_cache_hit_tokens":${promptTokens / 2},"completion_tokens_details":{"reasoning_tokens":${reasoningTokens}}}
    """.trimIndent()

    private fun composeReply(userText: String, toolResults: List<AgentMessage>): Pair<String, String> {
        val cleanTopic = userText.trim().replace('\n', ' ').take(28).ifBlank { "多氮化合物与分子对称性" }
        val reasoning = buildString {
            append("这是一条本地合成的思考链（离线演示模式，不消耗 token、不发送网络请求）。\n")
            append("用户输入的核心主题是「$cleanTopic」。我打算分三层组织回答：")
            append("先给一个直观的结论与关键数据对照表，再给出可运行的代码示例，最后用 LaTeX 写出核心公式并列出后续行动清单。")
            if (toolResults.isNotEmpty()) {
                append("上一轮工具已经返回了工作区笔记索引，我会引用其中的具体笔记文件名，并把工具结论和推导区分开。")
            }
            append("同时注意排版：表格里放内联公式、代码块使用 Kotlin 语法、公式块独立成行，方便检验渲染器的基线对齐和代码高亮。")
        }

        val variant = Math.floorMod(userText.hashCode(), 3)
        val intro = if (toolResults.isNotEmpty()) {
            val firstLine = toolResults.last().content.lines().firstOrNull { it.startsWith("主题：") }.orEmpty()
            "结合刚才工作区扫描返回的结果（$firstLine），下面围绕 **$cleanTopic** 给出结构化总结："
        } else {
            "下面是围绕 **$cleanTopic** 的离线演示回答（由本机合成，不联网、不需要 API Key）："
        }

        val body = when (variant) {
            0 -> markdownChemistry(intro, cleanTopic)
            1 -> markdownCode(intro, cleanTopic)
            else -> markdownBranch(intro, cleanTopic)
        }
        return reasoning to body
    }

    private fun markdownChemistry(intro: String, topic: String): String = """
        $intro

        ### 1. 核心结论速览

        > 多氮物种的稳定性与几何构型强相关：平面 D₂h 构型的环状 N₄ 与链状开壳层构型在能量和电子态上差异显著。

        | 物种 | 对称性 | 键长 (Å) | 相对能量 (kcal/mol) | 说明 |
        | :--- | :---: | ---: | ---: | :--- |
        | N₂（参照） | D∞h | 1.10 | 0.0 | 三键极其稳定 |
        | 环状 N₄ | D₄h / D₂h | 1.39 | +118.5 | 含 ${'$'}N_4${'$'} 环张力与反芳香性争议 |
        | 链状 N₄ | C₂h | 1.25–1.41 | +64.2 | 单电子占据轨道数 ${'$'}n_\alpha - n_\beta${'$'} 可非零 |
        | N₄⁻ 自由基负离子 | C₂v | 1.21–1.44 | +72.8 | 自旋密度 ${'$'}\rho_{\alpha}-\rho_{\beta}${'$'} 集中两端 |

        对于 ${'$'}N_4^-${'$'} 体系，自旋极化后的总能量可以写成 ${'$'}E = E_0 + \Delta E_{\mathrm{corr}}${'$'}，其中开壳层修正满足：

        ${'$'}${'$'}\Delta E = \sum_{i \in \alpha} \varepsilon_i - \sum_{j \in \beta} \varepsilon_j + \frac{1}{2}\iint \frac{\rho(r_1)\rho(r_2)}{|r_1 - r_2|}\,dr_1 dr_2${'$'}${'$'}

        ### 2. 与主题「$topic」相关的判断清单

        - [x] 区分几何对称性与电子态对称性
        - [x] 用统一基组（如 def2-TZVP）比较单点能
        - [ ] 补充 UHF 波函数稳定性检验（`<S^2>` 接近 0.75 而非 1.0）
        - [ ] 导出计算输入卡并与实验红外频率对照

        常用电子态记号如 ${'$'}^{2}B_{1u}${'$'} 可以直接写在正文里，行内公式 ${'$'}k = A e^{-E_a / (RT)}${'$'} 与文字基线保持一致。

        参考资料可查看 [DeepSeek 官方站点](https://www.deepseek.com/)（仅在点击时由浏览器打开）。~~旧结论：链状构型必然比环状更不稳定~~ 已被上面的能量表修正。
    """.trimIndent()

    private fun markdownCode(intro: String, topic: String): String = """
        $intro

        ### 1. 分支树的非破坏合并（Kotlin 示例）

        针对「$topic」，在本地档案里我们始终坚持**非破坏分叉**：编辑旧提问不会覆盖原回答，而是长出一条新分支。核心遍历逻辑如下：

        ```kotlin
        data class Node(val id: String, val parentId: String?, val text: String)

        fun reconstructPath(all: List<Node>, leafId: String?): List<Node> {
            val byId = all.associateBy { it.id } // 索引加速 O(1)
            val path = ArrayDeque<Node>()
            var cursor = leafId?.let { byId[it] }
            while (cursor != null) {
                path.addFirst(cursor)          // 回溯到根再反转
                cursor = cursor.parentId?.let { byId[it] }
            }
            return path.toList()               // 复杂度 O(depth)
        }

        // 示例：两条分支共享前缀 u1 -> a1，之后各自分叉
        val shared = listOf(Node("u1", null, "根问题"), Node("a1", "u1", "回答 A"))
        ```

        测试覆盖率目标是行覆盖 `>= 90%`、分支覆盖 `>= 85%`。

        ### 2. 不同方案耗时对比

        | 策略 | 时间复杂度 | 是否保留旧分支 | 适用场景 |
        | :--- | :---: | :---: | :--- |
        | 原地覆盖 `UPDATE` | O(1) | 否 | 简单草稿 |
        | 非破坏子树分叉 | O(depth) | 是 | 对比不同模型/提示词 |
        | 全量深拷贝会话 | O(N) | 是（冗余大） | 导出快照 |

        结论：手机端 Room 数据库首选第二种方案，配合 `parentId` 索引查询很快。

        ### 3. 下一步建议

        1. 在输入框流式生成时直接再发一条，验证**排队自动续发**
        2. 打开右上角菜单选择**分支对比**，看两条路线的逐行差异
        3. 用菜单里的**导出 Markdown** 把当前分支或整棵分支树存成文件
    """.trimIndent()

    private fun markdownBranch(intro: String, topic: String): String = """
        $intro

        ### 1. 为什么本地分支档案比云端会话更可靠

        - **不丢上下文**：每次修改、重试或选择其他模型回答都会生成独立子节点，原始路径仍可随时切回。
        - **可审计的工具链**：每次工具调用都有独立 run 记录、步骤时间线和审批决策（只读 / 允许一次 / 本会话网站放行 / 拒绝）。
        - **本地导出自由**：支持导出当前分支或完整分叉树，思考过程自动折叠进 `<details>`，不污染正文。

        如果把一条会话看成有向无环森林，两条分支 ${'$'}B_1, B_2${'$'} 的公共祖先可以形式化为：

        ${'$'}${'$'}LCA(B_1, B_2) = \arg\max_{u \in B_1 \cap B_2} \mathrm{depth}(u), \qquad D(B_1 \setminus B_2) = \{v \in B_1 \mid \mathrm{depth}(v) > \mathrm{depth}(LCA)\}${'$'}${'$'}

        ### 2. 当前主题拆解：$topic

        1. 先确认分歧点（哪一句提问产生了两条不同回答）
        2. 对比两条分支的 token 用量与工具调用次数
        3. 决定把哪条分支设为当前活跃分支（`currentLeafId`）

        > 小提示：现在就可以点任意历史提问下方的「编辑」或「重试」制造分叉，再到右上角菜单里点「分支对比」查看 LCS 行级差异。

        - [x] 本地 Room 持久化分支指针
        - [x] 支持搜索正文与思考过程
        - [ ] 试试在流式输出时再输入一句话排队发送
    """.trimIndent()

    private fun jsonQuote(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                else -> if (ch.code >= 0x20) append(ch)
            }
        }
        append('"')
    }
}
