package com.example.dalyoko.data

import androidx.room.withTransaction
import com.example.dalyoko.data.local.AgentRunEntity
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.ConversationEntity
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.RunStatuses
import com.example.dalyoko.data.local.RunStepEntity
import com.example.dalyoko.data.local.encodeToolCalls
import com.example.dalyoko.harness.ToolCall
import java.util.UUID
import kotlinx.coroutines.flow.first

class DemoArchiveSeeder(
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
) {
    suspend fun existingIds(): Set<String> =
        settingsStore.demoConversationIds.first().filter { database.conversationDao().get(it) != null }.toSet()

    suspend fun seed(): List<String> {
        val existing = existingIds()
        if (existing.isNotEmpty()) return existing.toList()

        val baseTime = System.currentTimeMillis()
        var clock = baseTime - 60 * 60_000L
        fun tick(stepMs: Long = 45_000L): Long {
            clock += stepMs
            return clock
        }
        fun uuid() = UUID.randomUUID().toString()

        val seededIds = mutableListOf<String>()
        val allRuns = mutableListOf<AgentRunEntity>()
        val allSteps = mutableListOf<RunStepEntity>()
        val convSummaries = mutableListOf<ConversationEntity>()
        val allMessages = mutableListOf<MessageEntity>()

        fun addConversation(
            id: String,
            title: String,
            model: String,
            updatedAt: Long,
            leafId: String,
            messages: List<MessageEntity>,
        ) {
            seededIds += id
            convSummaries += ConversationEntity(
                id = id,
                title = title,
                currentLeafId = leafId,
                modelId = model,
                createdAt = messages.minOf { it.createdAt },
                updatedAt = updatedAt,
            )
            allMessages += messages
        }

        fun assistant(
            convId: String,
            parentId: String,
            content: String,
            time: Long,
            runId: String,
            reasoning: String? = null,
            toolCalls: List<ToolCall> = emptyList(),
        ) = MessageEntity(
            id = uuid(),
            conversationId = convId,
            parentId = parentId,
            role = MessageRoles.ASSISTANT,
            content = content,
            reasoningContent = reasoning,
            toolCallsJson = if (toolCalls.isEmpty()) null else encodeToolCalls(toolCalls),
            runId = runId,
            model = "deepseek-reasoner",
            provider = "deepseek",
            createdAt = time,
            usageJson = """{"prompt_tokens":1240,"completion_tokens":520,"total_tokens":1760,"prompt_cache_hit_tokens":640,"completion_tokens_details":{"reasoning_tokens":210}}""",
        )

        fun user(convId: String, parentId: String?, text: String, time: Long) = MessageEntity(
            id = uuid(),
            conversationId = convId,
            parentId = parentId,
            role = MessageRoles.USER,
            content = text,
            model = "deepseek-reasoner",
            provider = "deepseek",
            createdAt = time,
        )

        fun recordRun(
            convId: String,
            userId: String,
            runId: String,
            start: Long,
            end: Long,
            toolUsed: Boolean,
            titleDetail: String,
        ) {
            allRuns += AgentRunEntity(
                id = runId,
                conversationId = convId,
                userMessageId = userId,
                status = RunStatuses.COMPLETED,
                modelId = "deepseek-reasoner",
                startedAt = start,
                finishedAt = end,
                taskMode = toolUsed,
            )
            allSteps += RunStepEntity(uuid(), runId, "START", "开始执行任务", "deepseek-reasoner · 本地演示分支档案", start + 30)
            allSteps += RunStepEntity(uuid(), runId, "MODEL", "等待模型回复", "流式输出已完整落库", start + 500)
            if (toolUsed) {
                allSteps += RunStepEntity(uuid(), runId, "MODEL", "请求调用工具", "demo_workspace_scan", start + 900)
                allSteps += RunStepEntity(uuid(), runId, "READ", "读取工作区", "demo_workspace_scan", start + 1100)
                allSteps += RunStepEntity(uuid(), runId, "TOOL_RESULT", "demo_workspace_scan · 已返回", titleDetail, start + 1300)
            }
            allSteps += RunStepEntity(uuid(), runId, "FINAL", "完成回答", "COMPLETED", end - 50)
        }

        // 1. Rich chemistry conversation with 3 top-level branches and a nested fork.
        val c1 = "demo-chem-${uuid().take(8)}"
        val m = mutableListOf<MessageEntity>()
        val u1 = user(c1, null, "比较环状 N₄ 与链状 N₄⁻ 自由基负离子的电子结构和相对稳定性，给我一个对照表和关键能量公式。", tick())
        val r1 = uuid()
        m += u1
        val a1Text = """
            两类构型的核心差别在于 **π 电子离域 vs 局域自旋**。先看总览表（数值为演示用合成数据，非真实计算输出）：

            | 构型 | 对称性 | 平均 N–N 键长 (Å) | 相对能量 | 自旋多重度 |
            | :--- | :---: | ---: | ---: | :---: |
            | 环状 N₄ | D₂h | 1.39 | +118.5 kcal/mol | 单重态 ${'$'}S=0${'$'} |
            | 链状 N₄⁻ | C₂v | 1.21–1.44 | +72.8 kcal/mol | 二重态 ${'$'}S=\frac{1}{2}${'$'} |

            开壳层体系的总自旋算符期望值为：

            ${'$'}${'$'}\langle \hat{S}^2 \rangle = S(S+1) + \sum_{i<j} \langle \hat{s}_i \cdot \hat{s}_j \rangle${'$'}${'$'}

            - 环状 N₄ 的张力能与键角形变强耦合
            - 链状 N₄⁻ 的额外电子主要占据端基反键轨道
        """.trimIndent()
        val a1 = assistant(c1, u1.id, a1Text, tick(), r1, reasoning = "先按对称性与未成对电子数分类，再列出能量与键长对照；所有数值明确标注为演示数据。")
        m += a1
        recordRun(c1, u1.id, r1, u1.createdAt, a1.createdAt, false, "")

        // Branch A (main leaf): deeper 3-level chain with tool call
        val uA = user(c1, a1.id, "沿着「链状 N₄⁻ 更稳定」这条思路继续：查一下工作区里的计算笔记，给出 DFT 泛函选择和自旋污染检验清单。", tick())
        m += uA
        val callId = "demo-call-chem-1"
        val toolSpecCall = ToolCall(callId, "demo_workspace_scan", """{"topic":"N4- DFT 泛函与自旋污染"}""")
        val rA1 = uuid()
        val aToolCall = assistant(
            c1, uA.id, "我先检索本地笔记索引中的泛函与基组记录。", tick(), rA1,
            reasoning = "用户明确要求结合工作区笔记，先调用只读扫描工具。",
            toolCalls = listOf(toolSpecCall),
        )
        m += aToolCall
        val tMsg = MessageEntity(
            id = uuid(), conversationId = c1, parentId = aToolCall.id, role = MessageRoles.TOOL,
            content = "【演示工作区扫描 · 本地合成结果】\n1. notes/dft-workflow.md — B3LYP/def2-TZVP、色散校正 D3(BJ)\n2. notes/n4-radical.md — 建议检验 UHF 稳定性与 <S^2> = 0.75\n（合成工具结果）",
            toolCallId = callId, runId = rA1, createdAt = tick(12_000L),
        )
        m += tMsg
        val aA = assistant(
            c1, tMsg.id,
            """
            已查到工作区笔记 `notes/dft-workflow.md` 与 `notes/n4-radical.md` 的相关记录，整理如下：

            ### 推荐的计算与校验流程

            1. 几何优化先用 **B3LYP-D3(BJ) / def2-SVP**，再用 **def2-TZVP** 做单点精修
            2. 对开壳层 N₄⁻ 必须做 **UHF 稳定性检验** 与自旋污染监控
            3. 对比自旋密度 ${'$'}\rho(r) = \rho_\alpha(r) - \rho_\beta(r)${'$'} 的端基分布

            ```python
            def spin_contamination(expect_s2: float) -> float:
                ideal = 0.75  # 二重态 S=1/2
                return abs(expect_s2 - ideal)

            assert spin_contamination(0.753) < 0.01
            ```

            - [x] 读取本地笔记索引
            - [x] 确认基组递进顺序
            - [ ] 用纯合成数据在测试脚本里验证输入卡模板（不联网、不跑真实量化计算）
            """.trimIndent(),
            tick(), rA1,
            reasoning = "工具返回了两篇笔记名，引用它们的真实文件名并给出基组递进与 <S^2> 判据。",
        )
        m += aA
        recordRun(c1, uA.id, rA1, uA.createdAt, aA.createdAt, true, "命中 dft-workflow.md / n4-radical.md")

        // Branch B (fork from a1): argues ring strain correction matters more, great diff against aA
        val uB = user(c1, a1.id, "换个角度：不要急着看链状，重点讨论环状 N₄ 的张力能、反芳香性来源和实验观测困难。", tick())
        m += uB
        val rB = uuid()
        val aB = assistant(
            c1, uB.id,
            """
            这条分支专门讨论**环状路线**，和「链状 N₄⁻ 优先」那条分支形成鲜明对比：

            ### 环状 N₄ 的张力与电子结构

            - 四元环键角被迫接近 ${'$'}90^\circ${'$'}，偏离理想 sp² 夹角 ${'$'}120^\circ${'$'}，产生巨大的角张力
            - 若 π 电子数为 4（环丁二烯类似物），则满足 ${'$'}4n${'$'} 反芳香性判据（${'$'}n=1${'$'}）
            - 环张力修正项可写为 ${'$'}E_{\mathrm{strain}} = E_{\mathrm{ring}} - E_{\mathrm{strain-free}}${'$'}

            | 评价维度 | 环状 N₄ | 链状 N₄⁻ |
            | :--- | :---: | :---: |
            | 动力学稳定性 | 极低（易开环） | 中等（端基电荷离域） |
            | 实验捕获温度 | 需极低温基质隔离 | 相对温和 |
            | 主要失稳通道 | 开环 → 两个 N₂ | 解离 → N₂ + N₂⁻ |

            > 结论修正：不能只看单点电子能，必须同时比较 **开环势垒** 与 **解离势垒**。
            """.trimIndent(),
            tick(), rB,
            reasoning = "故意给出与另一分支相反的优先级判断，方便用户用分支对比看行级 diff。",
        )
        m += aB
        recordRun(c1, uB.id, rB, uB.createdAt, aB.createdAt, false, "")

        // Nested branch C forking inside Branch A's user prompt uA (alternative answer to uA)
        val rC = uuid()
        val aC = assistant(
            c1, uA.id,
            """
            （这是从同一提问长出的**另一条回答分支**，用来演示非破坏重试）

            不用复杂流程，先记住一句话：**先查 ${'$'}\langle \hat{S}^2 \rangle${'$'}，再谈能量差**。

            ${'$'}${'$'}\eta = \frac{\langle \hat{S}^2 \rangle_{\mathrm{UHF}} - 0.75}{0.75} \times 100\%${'$'}${'$'}

            只要偏差超过 ${'$'}5\%${'$'}，单参考波函数的能量差就不可信，应该换用更稳健的多参考诊断或换基组复算。

            想切回有表格和代码的那条分支，点右上角 **分支图** 或 **分支对比** 即可。
            """.trimIndent(),
            tick(), rC,
            reasoning = "简洁版回答，只保留自旋污染判据公式。",
        )
        m += aC
        recordRun(c1, uA.id, rC, uA.createdAt, aC.createdAt, false, "")

        addConversation(c1, "演示 · 多氮 N₄ 构型与分支推导", "deepseek-reasoner", baseTime, aA.id, m)

        // 2. Kotlin / Agent architecture conversation with 2 branches
        val c2 = "demo-code-${uuid().take(8)}"
        val m2 = mutableListOf<MessageEntity>()
        val c2u1 = user(c2, null, "帮我设计一个 Android 端的对话分支与发送队列方案：运行中还能输入，支持排队和打断。", tick())
        val c2r1 = uuid()
        m2 += c2u1
        val c2a1 = assistant(
            c2, c2u1.id,
            """
            推荐采用 **单 Job 协调器 + 内存队列状态机**，不要把 Job 生命周期绑在 Compose 界面上：

            ```kotlin
            class SendQueue {
                private val items = ArrayDeque<QueuedDraft>()
                fun enqueue(draft: QueuedDraft) { items.addLast(draft) }
                fun next(): QueuedDraft? = if (items.isEmpty()) null else items.removeFirst()
                fun snapshot(): List<QueuedDraft> = items.toList()
            }
            ```

            ### 三种运行中操作语义

            | 用户操作 | 行为 | 是否中断当前流 |
            | :--- | :--- | :---: |
            | 排队发送 | 追加到队尾，当前轮 COMPLETED 后自动续发 | 否 |
            | 立即发送 | 提到队首并立刻发送 | 是 |
            | 打断发送 | 取消当前 Job，保留 partial 后发送新内容 | 是 |

            公式上排队延迟满足 ${'$'}T_{\mathrm{wait}} = \sum_{i=1}^{k-1} t_i${'$'}，因此在 UI 上一定要给出**待发送队列卡片**和取消按钮。
            """.trimIndent(),
            tick(), c2r1,
            reasoning = "区分队列持久化与内存态：进程内队列放 ViewModel/协调器层，避免旋转屏幕丢失但又不写入消息表。",
        )
        m2 += c2a1
        recordRun(c2, c2u1.id, c2r1, c2u1.createdAt, c2a1.createdAt, false, "")

        val c2u2 = user(c2, c2a1.id, "如果队列里连续排了 3 条，自动续发时 expectedLeaf 过期怎么办？", tick())
        m2 += c2u2
        val c2r2 = uuid()
        val c2a2 = assistant(
            c2, c2u2.id,
            """
            关键点是**每次出队都重新 `planTurn`**，而不是入队时缓存 `TurnPlan`：

            - 入队时只存纯数据：`text`、`attachments`、`taskMode`、`model`、`thinking`
            - 出队瞬间读取最新的 `conversation.currentLeafId` 和 `allMessages` 计算 `expectedLeaf`
            - 发送前若用户手动切了分支或编辑了历史，则暂停自动续发并提示用户，避免悄悄串分支

            这样即使前一轮回复触发了自动标题或叶子更新，队列依然严丝合缝地接在当前分支末尾。
            """.trimIndent(),
            tick(), c2r2,
        )
        m2 += c2a2
        recordRun(c2, c2u2.id, c2r2, c2u2.createdAt, c2a2.createdAt, false, "")

        val c2uAlt = user(c2, c2a1.id, "换个思路：如果允许「插队立即发送」，UI 按钮应该怎么摆最不误触？", tick())
        m2 += c2uAlt
        val c2rAlt = uuid()
        val c2aAlt = assistant(
            c2, c2uAlt.id,
            """
            运行中输入框右侧保持两个清晰分离的按钮：

            1. **主按钮（圆形发送/停止切换）**：默认点击 = 加入排队；流式时左侧额外保留方形 **停止** 按钮
            2. 待发送卡片内提供「**立即发送**」文字按钮（明确弹出说明会打断当前回复）

            > 反例（不推荐）：把停止按钮藏在长按菜单里。停止是安全操作，必须一键可达。
            """.trimIndent(),
            tick(), c2rAlt,
        )
        m2 += c2aAlt
        recordRun(c2, c2uAlt.id, c2rAlt, c2uAlt.createdAt, c2aAlt.createdAt, false, "")

        addConversation(c2, "演示 · 分支与发送队列架构", "deepseek-flash", baseTime - 2_000L, c2a2.id, m2)

        // 3. Writing / Markdown showcase conversation
        val c3 = "demo-md-${uuid().take(8)}"
        val m3 = mutableListOf<MessageEntity>()
        val c3u1 = user(c3, null, "给我演示一下 DALYOKO 的 Markdown 与公式排版能力，顺便整理一份 ACS 1996 结构图绘制规范清单。", tick())
        val c3r1 = uuid()
        m3 += c3u1
        val c3a1 = assistant(
            c3, c3u1.id,
            """
            ### ACS 1996 绘图规范速查（本地演示）

            | 参数 | 推荐值 | 备注 |
            | :--- | :---: | :--- |
            | 字体 | Arial | 字号 `10 pt` |
            | 标准键长 | `14.40` | 固定模板比例，禁止拉伸 |
            | 键粗 | 0.6 pt（演示） | 与整体比例协调 |

            连接朝向规则示例：氧连接用 `OAc`、`OBz`（不加多余短横线），环内立体键优先用显式 H 而不是楔形键。

            行内公式测试：活化能 ${'$'}E_a = 50.2\ \mathrm{kJ\,mol^{-1}}${'$'}，平衡常数 ${'$'}K = \frac{[P]}{[R]}${'$'}。

            ${'$'}${'$'}k(T) = A \exp\left(-\frac{E_a}{RT}\right)${'$'}${'$'}

            - [x] 表格与对齐
            - [x] 代码与行内代码 `14.40`
            - [x] 公式基线对齐
            - [ ] 点右上角「导出 Markdown」保存这份笔记

            ~~旧版键长 12.0 已弃用~~ → 统一使用 **14.40**。详情见 [DeepSeek](https://www.deepseek.com/)。
            """.trimIndent(),
            tick(), c3r1,
            reasoning = "把用户关心的 ACS 1996 参数整理成表格，并覆盖任务列表、删除线、行内与块级公式。",
        )
        m3 += c3a1
        recordRun(c3, c3u1.id, c3r1, c3u1.createdAt, c3a1.createdAt, false, "")

        addConversation(c3, "演示 · Markdown 与 ACS 规范速查", "deepseek-flash", baseTime - 4_000L, c3a1.id, m3)

        database.withTransaction {
            convSummaries.forEach { database.conversationDao().insert(it) }
            allMessages.forEach { database.messageDao().insert(it) }
            allRuns.forEach { database.agentRunDao().insert(it) }
            allSteps.forEach { database.agentRunDao().addStep(it) }
            convSummaries.forEach { conv ->
                database.conversationDao().updateLeaf(conv.id, conv.currentLeafId, conv.updatedAt)
            }
        }
        settingsStore.setDemoConversationIds(seededIds.toSet())
        return seededIds
    }

    suspend fun clear(): Int {
        val ids = settingsStore.demoConversationIds.first()
        var removed = 0
        database.withTransaction {
            for (id in ids) {
                if (database.conversationDao().get(id) != null) {
                    database.conversationDao().delete(id)
                    removed++
                }
            }
        }
        settingsStore.setDemoConversationIds(emptySet())
        return removed
    }
}
