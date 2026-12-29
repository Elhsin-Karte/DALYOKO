# DALYOKO（DALЁKO）—— Android 端个人 AI Agent 工作台

DALYOKO 是一款运行在 Android 手机上的原生 AI Agent 应用，使用 **Kotlin + Jetpack Compose + Room** 构建。它把多服务商大模型对话、非破坏性多分支消息树、DeepSeek 历史档案导入续聊、工作区文件工具、工具权限审批、人民币预算与费用账本、A/B 分支试做、可编辑上下文和聊天记录备份放在同一个本地应用里，**不依赖电脑常开**。

- GitHub 仓库：<https://github.com/Elhsin-Karte/DALYOKO>
- 评阅对应版本：分支 `main`。课程评阅具体对应的 Git commit SHA 以 Canvas PDF 主文档标注为准（README 位于提交内部，无法自引用自身 commit 哈希）。
- 包名与数据库：正式包名 `com.example.dalyoko`（`versionName "1.0"`，`versionCode 1`），隔离测试包名 `com.example.dalyoko.validation`；本地数据库 **Room v11**。
- 许可证：项目自身代码采用 [MIT License](LICENSE)；第三方组件遵循各自许可证（见文末「引用与复用的外部资源」）。

> **关于离线演示与验证边界（请先读）**：本项目的「离线演示模式」是**本地脚本化的合成回复与合成工具数据**，用于在没有 API Key、不联网的情况下体验流式渲染、分支树、工具卡、试做与预算界面，**不是手机端离线大模型推理，也不代表真实模型的回答质量**。本文所有截图均为本机合成演示数据截图；自动化测试使用假模型 Provider、合成 ZIP 与本地回环 HTTP 服务器，**不调用真实付费 API**，也不使用任何真实私人聊天记录或密钥。

---

## 一、项目背景与目标

### 1. 面向谁、解决什么问题

本项目面向需要在手机上长期处理个人聊天记录与学习/工作资料、同时在意 **API 花费**、**文件安全** 与 **数据可迁移性** 的用户（例如把多年 DeepSeek 对话导出后继续追问、整理化学/理工学习笔记与项目文档的学生和个人开发者）。

现有使用方式存在几个具体痛点：

1. **历史档案难以续聊与分叉**：从网页端导出的长聊天记录只能在电脑上翻阅；在手机上继续讨论时，一旦重新提问或改写问题就容易覆盖原有脉络。
2. **Agent 工具黑盒与副作用风险**：让模型读写文件、执行命令时，用户难以确认它会改哪些文件、改错了能不能撤销。
3. **Token 与费用失控**：长上下文重复发送很贵；尤其是 PDF/Word 等附件上传到服务商后，模型请求里只有一个很短的 `file_id`，本地按字符估算严重偏低，预算检查若放在上传之后就会「先花钱/先外发，后发现超支」。
4. **数据锁定与隐私顾虑**：聊天与附件分散在云端，导出备份缺少完整性校验；把 API Key 交给第三方客户端又担心泄露。

### 2. 已完成的核心功能与完成判据

| 模块 | 已实现功能 | 如何判断已完成 / 可检验入口 |
| :--- | :--- | :--- |
| 多模型接入 | 内置 DeepSeek 官方接口，支持自定义 OpenAI 兼容与 Anthropic Messages API 服务商配置；按 profile 独立 Key 存储（Android Keystore 加密） | 设置页添加/切换服务商；自定义地址强制 HTTPS；MockWebServer 测试校验请求头、模型字段与方言 |
| 多分支消息树 | 编辑提问、重新生成、从历史节点续聊均新建分支而不覆盖旧节点；分支切换、叶分支列表、分支对比 | 分支树与对比页实时显示分叉点与差异；`BranchCompare` 单测与 UI 测试 |
| DeepSeek 档案导入 | 支持官方导出 v3 ZIP（`manifest.json` + `chat_sessions/*.json`），预览索引、搜索、选择性导入、重复策略、缺失附件补全 | 导入页选择 ZIP → 预览 → 勾选 → 导入；仓库自带 `examples/sample-deepseek-export.zip` 可直接演示 |
| 工作区与权限 | 「聊天 / 计划 / 执行」三档权限；文件读写与局部编辑、只读检索工具；写前快照与冲突安全回滚；工具审批卡 | 普通聊天零工具下发；未授权写入被拦截；写文件生成快照且回滚前核对当前哈希 |
| 人民币预算与费用账本 | 发送前 Token 估算、每日/单任务预算与请求次数上限、预留—结算—待核对账本、缓存分类计价、严格预算模式 | 设置 → 「预算与费用账本（人民币）」；账本按次记录，**删除对话不会重置费用账本**；本轮新增严格预算附件上传前拦截（见第五节专项验收） |
| A/B 分支试做 | 从同一节点创建 A/B 试做分支，共享总预算、独立文件沙盒、行级差异、整文件或按段采用、采用撤销、结果卡 | 试做页创建并执行 A/B → 对比差异 → 勾选部分段采用 → 撤销后原件逐字节恢复 |
| 可编辑上下文 | 固定事实（硬约束）、消息引用、最近轮次保留、按需附件、工具组与权限取交集、分段摘要缓存与原文溯源 | 聊天上下文面板调整参数后显示 Token 预估、缓存复用段数与来源消息 |
| 备份与恢复 | `.dalyoko` 聊天记录完整备份：单事务一致性快照、逐条目 SHA-256、导出落盘后回读核验、恢复前完整性校验、独立副本/合并两种恢复模式 | 设置 → 「聊天记录完整备份与恢复（.dalyoko）」；篡改或孤立附件备份在恢复前被拒绝 |

备份范围边界（如实说明）：`.dalyoko` 备份包含选定或全部会话的完整消息树（含所有分支）、可读取的本地附件字节、固定事实、手动引用与检查点元数据，**绝不导出 API Key**；它不包含整个工作区文件、完整费用账本与调度记录，不等同于整机全量应用迁移。若附件只有远程标识或本地缺失，会如实标记 `PARTIAL`（部分附件未打包）并列出缺失清单。

### 3. 最小可用流程（端到端主链路）

> 导入 DeepSeek ZIP → 本地恢复多分支消息树并展示在对话页 → 用户输入新消息并选择服务商/模型/权限 → 组装上下文与预算预留 → 流式请求模型（离线演示则走本地合成 Provider）→ 流式落库回复 → 支持继续分叉、工具调用审批、文件快照与回滚、账本结算和完整备份。

---

## 二、课程知识与核心设计

下面列出的数据结构、算法与复杂度均对应当前仓库真实源码，并给出选型理由与取舍。

### 2.1 有向树（消息分支树）与哈希索引路径重建

- **数据模型**：Room 表 `messages` 中每条消息含 `id`（主键）与 `parentId`（父消息 ID），构成一棵非破坏的有向树（森林中的多棵树对应导入的多个会话；同一会话内为单根多分支树）。`conversations.currentLeafId` 只是「当前浏览/续聊指针」，指向任意叶或中间节点，**移动它不删除任何历史节点**。
- **路径重建**（[`HarnessRepository.reconstructPath`](app/src/main/java/com/example/dalyoko/data/local/HarnessRepository.kt) 与 [`BranchCompare.reconstructBranchPath`](app/src/main/java/com/example/dalyoko/data/local/BranchCompare.kt)）：
  1. 先用 `HashMap` / `associateBy` 把消息列表建成 `id → Message` 索引；
  2. 从叶节点沿 `parentId` 向上回溯，用 `HashSet` 记录已访问节点防止父链损坏成环导致死循环；
  3. 最后 `asReversed()` 得到「根 → 叶」顺序。
  - **时间/空间**：设会话消息数为 $N$、目标分支深度为 $L$，建索引 $O(N)$，回溯 $O(L)$，合计 **$O(N + L)$ 时间、$O(N + L)$ 空间**；若索引已在外层建好，单次回溯仅 **$O(L)$**。
  - **选型理由**：树结构天然表达「一个问题长出多个答案分支」。编辑重试只是在原父节点下追加新子节点，旧分支依然完整可达，彻底避免线性聊天「覆盖后找不回」的问题。
- **叶分支枚举**（`listLeafSummaries`）：利用 `HashSet` 收集所有有活跃子节点的 `parentId` 集合，再对每个节点做一次 `id !in parentIdsWithActiveChild` 判断筛出叶节点（排除 `TOOL` 与 `STREAMING` 中间态）。
  - **取舍分析**：用 $O(N)$ 额外哈希空间把「找出所有叶子」从朴素两重循环的 $O(N^2)$ 降到 **$O(N)$ 时间**。如实指出当前一个可优化点：随后为每个叶生成摘要时各自调用了一次 `reconstructBranchPath`（每次内部重建 `HashMap`），$K$ 个叶时总开销为 $O(K \cdot N)$；后续若共享一次外层 `byId` 索引可降为 $O(K \cdot L)$。分支极多（数千分支）的场景下这项优化有实际意义。

### 2.2 最近公共前缀（LCA）与行级 LCS 动态规划 Diff

分支对比与 A/B 试做文件差异使用 **最长公共子序列（LCS）** 思想，代码位于 [`BranchCompare.kt`](app/src/main/java/com/example/dalyoko/data/local/BranchCompare.kt) 的 `diffTextLines` / `compareBranches` 与 [`TrialSegments.kt`](app/src/main/java/com/example/dalyoko/harness/trial/TrialSegments.kt)。

1. **分叉点定位**：两条根→叶路径按前缀逐位比较消息 ID，得到共同前缀长度 `common` 与 `lcaMessageId`（共同前缀最后一个节点）。时间 **$O(\min(L_1, L_2))$**。
2. **公共前后缀裁剪**：行级 diff 先剥离完全相同的行前缀和后缀，只对真正分歧的中段 `midA`、`midB`（长度 $n'$、$m'$）建 DP 表。对多数「只改几行」的文本，裁剪后 $n', m'$ 很小，大幅减少计算量。
3. **LCS 状态转移与正确性依据**：
   - 定义 $dp[i][j]$ 为后缀 `midA[i:]` 与 `midB[j:]` 的最长公共子序列长度；
   - 当 `midA[i] == midB[j]` 时 $dp[i][j] = dp[i+1][j+1] + 1$，否则 $dp[i][j] = \max(dp[i+1][j], dp[i][j+1])$；
   - 自底向上填表（`i` 从 `lastIndex` 到 `0` 倒序、`j` 同理）保证依赖项已计算，随后从 `(0,0)` 按同样条件贪心回溯输出 `SAME / LEFT_ONLY / RIGHT_ONLY`。这满足最优子结构：首字符相等时必然存在一条包含该匹配的最长公共子序列，否则最优解必在「跳过 A 当前行」或「跳过 B 当前行」二者之一。
4. **复杂度与时空/鲁棒性取舍**：
   - 时间复杂度 **$O(n' \cdot m')$**。空间上 `diffTextLines` 使用扁平 `IntArray(rows * cols)`，**$O(n' \cdot m')$ 空间**（比二维 `Array<Array<Int>>` 少一层对象开销，缓存更友好）。
   - **防御性上限**：当 $n' \times m' > 200{,}000$（`MAX_LCS_CELLS`）时，不再建 DP 表，退化为把分歧中段整体标为 `LEFT_ONLY` 再标 `RIGHT_ONLY`。这是一个**有意的工程取舍**：牺牲极端大段文本的「最小行级 diff」，换取严格有界的内存（约 0.8 MB 整数数组）与确定的快速响应，避免在手机上因用户粘贴数万行文本导致 OOM 或界面卡死。
   - **按段采用中的逆序回放（`TrialSegments`）**：试做把 LCS 回溯得到的 `'S'/'D'/'I'` 操作流合并为连续变更段 `ChangeSegment`（用 `baseStartLine` 等字段记录基准行区间），中段阈值放宽到 `400,000` 格，超出时走回退分段。回放应用 `applyAllSegments` 时按 `baseStartLine` **从大到小降序**应用各段插入/删除——因为修改靠后的行不会改变靠前段落的行号，从本质上消除了补丁应用中的「行号偏移（offset shift）」问题，保证「基准 + 全部变更段」字节级可逆回放（有穷举/随机性质测试验证）。

### 2.3 文本分词、关键词索引与内容寻址摘要缓存

- **本地关键词提取**（`ContextSegments.extractKeywords`）：用正则匹配连续中文词段（2 字以上）与英文/数字标识符；对中文词段再滑窗生成二字组（bigram，例如 4 字词生成前若干 bigram 权重）写入 `LinkedHashMap<String, Int>` 计数。设文本长度为 $T$、不同 token 数为 $U$，统计时间 **$O(T)$**（哈希均摊 $O(1)$），排序取前 24 个关键词时间 **$O(U \log U)$**、空间 **$O(U)$**。
- **分段摘要缓存键**（`segmentSummaryCacheKey`）：缓存键同时绑定摘要策略版本号（`CURRENT_SUMMARY_POLICY_VERSION`）、是否离线演示模式、模型服务商 profile、模型 ID 以及分段内容键，分段正文与附件/固定事实内容用 **SHA-256（`MessageDigest`）** 计算摘要指纹（`contentVersionOf`）。这样一旦原文被编辑、模型切换或摘要提示策略升级，缓存键随之改变，**不会误命中过期摘要**（哈希内容寻址思想）。

### 2.4 两阶段预算记账、并发互斥与 Fail-Fast 前置守卫

预算与费用核心在 [`BudgetGate.kt`](app/src/main/java/com/example/dalyoko/data/budget/BudgetGate.kt) 与 `DeepSeekApi.kt`。

- **预留—结算两阶段状态机**：每次模型 HTTP 请求前在 Room 事务里写入 `RESERVED`（已预留额度并冻结 `max_tokens` 上界），收到流式结束后按实际 `usage` 结算为 `SETTLED` 并释放多余预留；遇到取消、断流或缺失/矛盾 `usage` 时不把费用伪造成 0，而是转入 `PENDING_REVIEW`（待核对）继续占用额度保护预算，4xx 明确拒绝类请求才释放预留。每日预算与任务池预算都在预留前校验。
- **并发互斥防超支（TOCTOU 防护）**：`BudgetGate` 用 Kotlin `Mutex.withLock` 把「读池已占用 + 读日已占用 + 计算可用额度 + 写预留行」包成临界区，避免两个并发协程同时看到「还剩 ¥1」各自花 ¥0.8 导致合计超支。账本写入与取消收尾（`NonCancellable` 中的预留状态清理/转待核对）保证协程被取消时账本状态不悬空。
- **整数与金额溢出防护**：金额内部一律用 `Long` 微元（1 元 = 1,000,000 微元）和 `BigDecimal` 运算，追加预算与费用相乘使用 `Math.addExact` / `longValueExact()`；溢出抛 `ArithmeticException` 时按安全方向转为 `PENDING_REVIEW` 或拒绝追加，绝不回绕成负数导致「越花余额越多」。残缺的 token 字段（缺输入或缺输出、`NaN`/负数/非数字）解析返回 `null` 进入待核对，绝不把缓存损坏当作 0。
- **本轮核心修复：Fail-Fast 前置守卫（把无副作用的检查放在有副作用的操作之前）**：
  - **原设计缺陷**：`TaskCoordinator` 原先把附件落库提交 `commit()` 和 `uploadDocument()` 放在最前，模型预算检查却在之后的 `withAttempt` 里；同时 `withAttempt` 有 `hasUnboundedInput` 参数却从未被调用方传入 `true`。结果严格预算模式下发送 PDF/Word 时，预算检查还没运行就已经把文件上传给服务商；而后续请求里只有 `file_id`，本地估算器只按十几个字符估算输入 Token。
  - **修复后的执行顺序**：`严格预算检查与附件预算预检查（无网络副作用）` → `commit 消息与附件落库` → `上传文档 / 复用 remoteFileId` → `模型请求预算预留（再次校验 hasUnboundedInput）` → `模型 HTTP 请求`。前置守卫一旦拦截，数据库不插入新用户消息、`drafts` 暂存文件不删除、网络请求数为 **0**，`ChatViewModel` 通过预提交失败补偿表 `uncommittedSends` 把草稿文本和暂存附件列表完整恢复回输入框。

### 2.5 其他数据结构应用一览

| 场景 | 数据结构 / 算法 | 作用与复杂度要点 |
| :--- | :--- | :--- |
| 导入父子链重建（`DeepSeekExportImporter`） | `HashMap<Long, String>` 源消息 ID → 新消息 ID 映射 + `LinkedHashMap` 保持插入顺序 | 把导出 JSON 的数字 `id`/`parent_id` 映射到 Room 全局唯一字符串 ID，映射 $O(1)$ 均摊查询，整会话导入线性 $O(n)$ |
| 单条工具调用配对（`withStrictToolPairing`） | `ArrayList<String>` 待配对 `tool_call_id` 队列 + 配对修复 | 进程在工具批次中途被杀后，为缺失的 `tool_call` 补 `tool` 错误结果占位（内存中修复，不写假历史），保证模型 API 的调用配对约束 |
| 工具并发与队列串行 | `ConcurrentHashMap`、`synchronized(jobs)`、`Mutex` | 同一会话同一时刻只运行一个任务协程；工具审批、流式插话收件箱（`SteerInbox`）按状态机消费 |
| 备份与恢复一致性 | 单 Room 事务快照 + 逐条目流式 SHA-256 + `HashMap` 旧→新 ID 重映射 | 备份前校验父链/附件归属/叶指针无悬空引用；独立副本恢复相当于对消息树做**图同构重标号**，全部父子指针按映射表 $O(N)$ 重写 |

### 2.6 模块架构与「成熟库 vs 自研工作」边界

```text
┌─────────────────────────────────────────────────────────────┐
│ UI 层（Jetpack Compose + Material3）                         │
│ ChatScreen / SettingsScreen / ImportScreen / TrialStudioScreen│
└──────────────────────────┬──────────────────────────────────┘
                           │ StateFlow / Compose State
┌──────────────────────────▼──────────────────────────────────┐
│ 状态与协调层                                                 │
│ ChatViewModel / TaskCoordinator / SendSnapshotManager        │
│ ExecutionPolicy / PersistentTaskScheduler                    │
└──────────────┬───────────────────────────┬──────────────────┘
               │                           │
┌──────────────▼─────────────────┐ ┌───────▼────────────────────┐
│ 业务核心（纯 Kotlin 为主）       │ │ 持久化（Room / SQLite）     │
│ AgentEngine 工具循环            │ │ 消息树/附件/预算账本/快照   │
│ TurnPlan 上下文投影             │ │ 发送快照/试做/验收/草稿     │
│ BudgetGate 预算门控与预留结算   │ │ 非破坏迁移 v1…v10 → v11     │
│ ContextCompactor/Segments 压缩  │ └────────────────────────────┘
│ TrialManager 试做与 LCS 分段    │
│ DalyokoBackupEngine 备份校验    │
└──────────────┬─────────────────┘
               │ HTTP / SSE
┌──────────────▼──────────────────────────────────────────────┐
│ 外部模型 API（DeepSeek / OpenAI 兼容 / Anthropic）            │
│ 或本地离线演示 Provider（DemoChatModelProvider，不联网）       │
└─────────────────────────────────────────────────────────────┘
```

按课程要求说明成熟库与自研部分的边界（[`app/build.gradle.kts`](app/build.gradle.kts) 声明依赖）：

| 类型 | 组件 | 承担的工作 |
| :--- | :--- | :--- |
| 成熟框架/库 | Jetpack Compose BOM + Material3 + Activity Compose | 声明式 UI、列表与状态驱动重绘、Material 组件与主题 |
| 成熟框架/库 | AndroidX Room + KSP | SQLite 表映射、编译期 SQL 校验、`withTransaction` 事务、Flow 查询流、非破坏迁移执行 |
| 成熟库 | OkHttp 4 | HTTPS 连接池、流式 SSE 请求与取消（`call.cancel()`）、`POST /files` multipart 上传 |
| 成熟库 | kotlinx.serialization JSON | DTO 序列化/反序列化、流式 chunk 与工具参数 JSON 解析 |
| 成熟资源 | KaTeX 0.16.22（内置静态资源） | 在 WebView 中离线渲染 LaTeX 数学公式（不联网拉取字体/脚本） |
| 成熟框架 | JUnit4 + AndroidX Test + Compose UI Test + AndroidX Test Runner | JVM 单元测试、设备仪器测试、数据库迁移测试框架 |
| **本项目自研核心** | `harness/` 与 `data/` 下自研 Kotlin 代码 | 非破坏消息树与分支比较/LCS 分段、自研 `AgentEngine` 工具循环与三档权限策略（未引入 LangChain 等现成 Agent 框架）、预算预留结算与严格预算门控、上下文分段/缓存/固定事实、A/B 试做沙盒与采用撤销、`.dalyoko` 备份一致性引擎、DeepSeek v3 导入器、纯 Kotlin DOCX/Markdown 编解码与 PDF 导出排版、离线演示 Provider |

---

## 三、安装与运行

### 3.1 环境要求

- **JDK**：JDK 25（Android Studio 自带 JBR 即可；本机实测 `D:\Program Files\Android\jbr` 为 **OpenJDK 25.0.3**，系统 PATH 的 OpenJDK 23.0.2 同样可运行构建）。
- **Android SDK**：`compileSdk = 37`、`targetSdk = 37`（安装 **Android SDK Platform 37** 与对应 Build-Tools；本机 SDK 目录为 `D:\Android\Sdk`）。`minSdk = 26`（Android 8.0 及以上手机/模拟器可运行）。
- **构建工具**：项目自带 Gradle Wrapper（Gradle 9.6.0）、AGP 9.4.0、Kotlin 2.2.10、KSP 2.3.6。首次构建需联网下载 Gradle 发行版与 Maven 依赖（已缓存依赖后可用 `--offline` 离线构建）。
- **设备**：真机（USB 调试）或 Android 模拟器（本机仪器测试在 **Pixel 7 API 36、Android 16、x86_64、2 GB RAM / 2 核模拟器** 上执行）。**无需 root**。

### 3.2 配置 SDK 路径（不要提交 `local.properties`）

在项目根目录新建 `local.properties`（已列入 `.gitignore`），写入本机 Android SDK 路径，例如：

```properties
# Windows 推荐直接写正斜杠（零转义歧义），也可以用 D:\\Android\\Sdk 双反斜杠写法
sdk.dir=D:/Android/Sdk
```

> Windows 提示：把项目放在路径较短的目录（如 `D:\projects\dalyoko`）再构建。若目录嵌套过深导致完整文件路径超过 Windows 260 字符上限，AGP 可能在 `compileDebugJavaWithJavac` 阶段报 `java.io.IOException: Invalid file path`。

macOS / Linux 示例：`sdk.dir=/Users/你的用户名/Library/Android/sdk`。

### 3.3 构建、测试与 Lint 命令

Windows PowerShell（若使用 Android Studio JBR 25）：

```powershell
$env:JAVA_HOME = 'D:\Program Files\Android\jbr'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

# 1. 构建正式 debug APK（包名 com.example.dalyoko，versionName "1.0"）
.\gradlew.bat :app:assembleDebug

# 2. JVM 单元测试（纯桌面 JVM，无需模拟器）
.\gradlew.bat :app:testDebugUnitTest

# 3. Lint 静态检查
.\gradlew.bat :app:lintDebug

# 4. 隔离包仪器测试（包名 com.example.dalyoko.validation，绝不覆盖手机上的正式应用数据）
.\gradlew.bat :app:connectedDebugAndroidTest -PisolatedTest=true
```

Linux / macOS 对应把 `.\gradlew.bat` 换成 `./gradlew`（如已 `./gradlew` 权限不足先 `chmod +x gradlew`）。

构建产物位置：`app/build/outputs/apk/debug/app-debug.apk`。安装正式包请明确执行 `adb install -r app/build/outputs/apk/debug/app-debug.apk`（注意：**已升级过 Room v11 数据库的设备不能直接降级覆盖装回 Room v10 或更早的旧 APK**，Android Room 默认拒绝降级版本号；如需评测请用模拟器或新用户数据环境，不要卸载覆盖你存有重要数据的正式应用）。

### 3.4 最小使用示例 A：完全离线、免 API Key（评阅老师 3 分钟可跑完）

1. 安装并启动 App。在首页/抽屉或设置中开启 **「离线演示模式（免 API Key）」**（或首页欢迎页按钮「开启离线演示模式」）。此时服务商模型请求全部走本地脚本化 Provider，**不发任何网络请求**。
2. 点击首页 **「生成演示档案」**：自动创建 **3 组**带多分支、思考过程与工具调用记录的演示会话，并进入第一个会话。
3. 体验功能：
   - 在聊天页点 **「分支对比」**：查看不同分支的公共前缀消息数与行级差异；
   - 点击顶部 **「分支 N」**：切换不同分支叶节点；
   - 从抽屉进入 **分支试做**、**任务记录**、**设置 → 聊天记录完整备份与恢复（.dalyoko）**：在演示会话上导出一份 `.dalyoko` 备份，再作为「独立副本导入」恢复，验证消息树一致。
4. 清除演示数据：再次进入演示相关入口清理演示档案（只删带演示标记的会话，不动用户自己的会话）。

### 3.5 最小使用示例 B：导入仓库自带 DeepSeek 示例 ZIP

仓库提供了**完全人工编写的合成导出包**（不含任何真实个人数据）：

- 直接可导入的压缩包：[`examples/sample-deepseek-export.zip`](examples/sample-deepseek-export.zip)（也可下载仓库后自行用 `python examples/build_sample_zip.py` 重新打包）。
- 可读 JSON 源文件：[`examples/sample_export/`](examples/sample_export)（`manifest.json` 中 `export_format_version = 3`，两个会话文件位于 `chat_sessions/`）。

操作步骤：

1. 把 `examples/sample-deepseek-export.zip` 传到手机（模拟器可直接拖拽到模拟器窗口或在设备文件选择器 Download 目录中选中）。
2. 在 App 首页或抽屉点 **「导入对话」** → **「选择导出包」**，选中该 `.zip`。
3. 预期预览：显示 **2 个可导入会话**：
   - `合成示例：理想稀溶液与拉乌尔定律`（6 条消息，含 1 处分叉）
   - `合成示例：期末复习计划`（4 条消息，线性）
4. 点 **「全选」**（或逐个勾选），底部按钮变为 **「导入 2 个」** → 点击导入 → 显示 **「导入完成」**（导入 2 个会话、10 条消息、0 个附件；同一包重复导入默认按跳过策略不重复建会话，界面有重复策略说明）。
5. 点结果旁的 **「打开」** 进入 `合成示例：理想稀溶液与拉乌尔定律`：
   - 预期当前路径（`current_message_id = 104`）为 **4 条消息**，末条回复以「不能。溶质也有挥发性时…」开头；
   - 顶部叶分支入口显示该会话有 **2 个叶分支末端**（另一条分支为消息 `105→106` 的摩尔分数计算回答）；
   - 在「分支对比」中比较两条分支：公共前缀为 **2 条消息**（源消息 `101` 与 `102`），分叉后左右各 2 条消息；
   - 若已开启离线演示模式，可直接在这条导入历史后输入新问题并发送，体验「在导入的 DeepSeek 历史分支上继续聊天」且零网络扣费。

### 3.6 配置真实模型 API Key（可选，评阅时不强制）

- 进入 **「设置」→ API / 服务商设置**：内置 DeepSeek 或在「添加服务商」里配置 OpenAI 兼容 / Anthropic 的 HTTPS `baseUrl`。
- **API Key 由用户本人在 App 输入框输入**，通过 Android Keystore 的 AES-GCM 密钥加密后存于私有 SharedPreferences；Key **不会写入源码、Git、日志或 `.dalyoko` 备份**，也不会在不同服务商 profile 之间串发。
- 未保存 Key 时点击发送会被本地拦截并提示去设置 Key，**不会发出匿名模型请求**。
- **费用保护开关**：设置页找到 **「预算与费用账本（人民币）」**，可修改「每日预算上限（元）」「单任务默认预算（元）」「单任务最大请求次数」后点「保存预算参数」，或直接拨动 **「严格预算模式」** 开关（开关立即生效）。
  - 普通模式：文本和附件均可发送；带文档/图片时任务步骤与提示会提醒「服务端解析后的实际 Token 与费用可能超出本地预估」。
  - **严格预算模式**：要求模型配置了价格规则，且**无法可靠估算 Token 上界的文档/图片/远程 `file_id` 输入会在上传前和模型请求前被暂停**，并弹出「严格预算保护：已在上传前暂停」说明（草稿和附件保留）；纯文本在预算充足、价格已配时正常发送。

### 3.7 仓库目录结构

```text
DALYOKO/
├── app/
│   ├── build.gradle.kts                 # AGP/Kotlin/Compose 配置与依赖声明
│   └── src/
│       ├── main/                        # 应用源码（ui/、harness/、data/）与内置 KaTeX 资源
│       ├── test/                        # JVM 单元测试（算法、预算、导入、文档编解码等）
│       └── androidTest/                 # 仪器测试（Room、迁移、TaskCoordinator 全链路、Compose UI）
├── docs/
│   └── screenshots/                     # README 引用的功能截图（均为本机合成演示数据）
├── examples/
│   ├── sample_export/                   # 合成 DeepSeek v3 导出 JSON 源文件（可直接查看）
│   ├── sample-deepseek-export.zip       # 可直接在 App 导入的示例 ZIP
│   └── build_sample_zip.py              # 仅用 Python 标准库重新打包示例 ZIP 的脚本
├── gradle/wrapper/                      # Gradle Wrapper
├── LICENSE                              # MIT License
├── build.gradle.kts / settings.gradle.kts / gradle.properties
└── README.md
```

---

## 四、功能展示

以下截图均来自本机模拟器运行本项目的实际界面，内容全部为**合成演示数据**（图内可见「演示」「合成走查」等标识），不含 API Key 或私人聊天。

### 4.1 多分支聊天与工具调用展示

![多分支聊天与工具调用](docs/screenshots/01-branch-chat-tools.png)

- 展示内容：会话标题「演示 · 多氮 N₄ 构型与分支推导」、顶部模型下拉、「分支 3」切换入口与「分支对比」入口；助手回复中的思考过程折叠卡、工具调用参数与本地合成工具结果卡；底部输入区与「聊天 / 思考模式」切换。
- 示例输入（演示会话中的用户提问）：关于 N₄ 构型与 DFT 泛函/基组查询的问题。
- 预期输出形态：流式思考过程 + 工具调用卡（JSON 参数与结构化结果）+ 正文回答；用户可基于任一历史节点重新提问长出第 2、第 3 个分支而不覆盖前文。

### 4.2 分支对比与行级差异（LCA 前缀 + LCS）

![分支对比与行级差异](docs/screenshots/02-branch-diff-lcs.png)

- 展示内容：选择两个叶分支后展示消息数、用户轮次、字符数、Token 统计；标出「共同前缀 3 条消息，之后开始分叉」以及仅左/仅右消息数；下方用红色（仅左分支）与绿色（仅右分支）标出行级 diff。
- 对应算法：`compareBranches` 先求共同前缀定位 `lcaMessageId`，再对分叉文本做带 `200,000` 格上限守卫的 LCS 行级 diff（见 2.2 节）。

### 4.3 人民币预算与逐次费用账本

![人民币费用账本](docs/screenshots/03-budget-ledger.png)

- 展示内容：任务卡片上聚合显示「已结算 ¥0.0228 · 已预留 ¥0.0060」「待核对 ¥0.0150 · 剩余预算 ¥0.9563 / ¥1.00」；展开账本后按主模型、子任务、兼容重试、手动摘要、自动预热、打断重采样逐次列出模型、父子尝试关系（`父` attempt ID）与状态（已结算/待核对/已预留/未定价）。
- 示例输入：合成走查任务（受控模拟多类尝试结果）。
- 预期输出：价格已知的按缓存/输入/输出分项精确结算；缺用量或无法定价的不会伪装成 ¥0 已结算，而是进入「待核对」或「未定价」，预留额度继续受保护，支持人工核对与导出不含会话正文的 CSV。

### 4.4 可编辑上下文与固定事实

![可编辑上下文](docs/screenshots/04-editable-context.png)

- 展示内容：发送预览（当前分支条数、本机分段数、选中摘要段数、缓存复用段数、Token 估算对比）、「固定事实 / 硬约束」逐条添加与原文溯源、「最近 N 轮原文保留」、「按需附件」（仅勾选的附件 ID 进入上下文）与「工具组（与权限档位取交集）」。
- 设计价值：把「压缩对话」从一次性的黑盒摘要变成用户可查看、可固定关键约束、可追溯原文的上下文编辑过程；分段摘要带内容哈希缓存，复用时不产生额外模型调用。

### 4.5 A/B 分支试做：行级差异、按段采用与撤销

![A/B 分支试做差异与按段采用](docs/screenshots/05-trial-diff-adopt.png)

- 展示内容：A/B 试做组的「文件差异与采用」页，展示 `plan.md` 在 A、B 分支的逐行红绿差异（红 `-` 删除、绿 `+` 新增），下方把差异合并为可选段（`段0`、`段1`、`段2`…）供用户勾选，支持「合入分支 A」「合入分支 B」「采用到真实工作区」，底部保留「采用记录（支持撤销并逐字节恢复）」。
- 设计价值：试做先只在隔离沙盒里改文件，**不直接动用户原件**；采用前重验原件版本是否被外部改动，撤销时逐字节恢复写前快照。

---

## 五、测试与结果

### 5.1 测试方法与测试分层

1. **JVM 单元测试（`app/src/test/`）**：JUnit4 + `MockWebServer` + 内存 `InMemoryBudgetStore` / 纯 Kotlin 对象。覆盖 Token/价格/缓存计算、账本预留结算与人工对账、防溢出与残缺 usage 判定、消息树与分支 diff、LCS 分段回放性质测试、导入 DTO 解析、文档编解码往返等。
2. **隔离包仪器测试（`app/src/androidTest/`）**：使用 `-PisolatedTest=true` 将包名改为 `com.example.dalyoko.validation`，在模拟器上用 **Room 内存数据库、Android 迁移测试框架（`MigrationTestHelper`）、真实 `TaskCoordinator` / `ChatViewModel` / `AgentEngine` / `DeepSeekExportImporter`** 测试完整流程。
   - 外部 HTTP 一律使用 `MockWebServer`（JVM）或测试内基于 `127.0.0.1` `ServerSocket` 的本地回环 HTTP 服务器（仪器测试，零新增 Gradle 依赖），通过**服务端实际收到的请求计数**断言「严格预算下 HTTP 请求数为 0」，比只看 UI 文案可靠得多。
   - Compose UI 测试使用 `createComposeRule()` 验证弹窗按钮与界面状态；遵循先销毁组合内容再关闭数据库的顺序避免异步 Flow 重查已关闭库。
3. **离线演示 Provider**：在 UI 走查中作为无网络输入源；不把它当作真实模型能力证明。

### 5.2 本轮 P0 专项：严格预算附件上传前拦截（TDD 先红后绿）

**问题复现与根因**：开启严格预算模式后发送 PDF/Word，原流程先执行 `commit()` 和 `uploadDocument()` 上传附件，再进入模型请求的 `BudgetGate.withAttempt`；且 `withAttempt` 的 `hasUnboundedInput` 参数从未被 `DeepSeekApi`/`AnthropicApi` 传入（默认 `false`），`InputEstimator` 又把 `file_id` 当短文本估 token。结果预算检查形同虚设，文件已经外发。

**修复前 RED 证据（已保存本地日志）**：在生产代码写桩/未修复状态下先跑测试，得到 **5 个目标 JVM 测试全部在业务断言失败（0 编译错误、0 非断言异常）**：
- `UsageIntegrityTest.strictModeStopsBeforeDocumentUpload`：`AssertionError: expected:<0> but was:<1>`——严格模式下模拟服务器收到了 **1 次** `/files` 文档上传请求（与审查反馈完全一致的复现结果）；
- `UsageIntegrityTest.strictModeStopsRemoteFileAndImageBeforeModelCall`：`ComparisonFailure: expected NO_UPPER_BOUND_STRICT but was UNPRICED_STRICT`——`hasUnboundedInput` 没传进去，先撞到了未定价分支；
- 新增 `StrictAttachmentBudgetJvmTest` 的 3 个测试因预检查尚未实现而断言失败。

**修复内容摘要**（[`BudgetGate.kt`](app/src/main/java/com/example/dalyoko/data/budget/BudgetGate.kt)、[`BudgetModels.kt`](app/src/main/java/com/example/dalyoko/data/budget/BudgetModels.kt)、[`DeepSeekApi.kt`](app/src/main/java/com/example/dalyoko/data/DeepSeekApi.kt)、[`AnthropicApi.kt`](app/src/main/java/com/example/dalyoko/data/AnthropicApi.kt)、[`TaskCoordinator.kt`](app/src/main/java/com/example/dalyoko/harness/TaskCoordinator.kt)）：
- `InputEstimator.hasUnboundedInput` 识别 `file`（`file_id`）、`image_url`、`image`、`document` 块并传入模型 `withAttempt`；`DeepSeekApi.uploadDocument` 自身在发 HTTP 前先调预算门控预检查。
- `BudgetGate.precheckUnboundedAttachments`：严格模式直接抛 `NO_UPPER_BOUND_STRICT`（不写账本行、发预算拦截事件供弹窗展示）；普通模式先检查日/池/请求次数是否已耗尽（已耗尽则同样 0 上传拦截），未耗尽则放行并通过独立的 `attachmentCostWarnings` 非阻塞流提示费用风险（不触发「预算不足中断」弹窗）。
- `TaskCoordinator` 在 `commit()` 和 `toRequestMessages(upload)` **之前**做预检查，并把上传放进带正确预算池键的 `AttemptContextElement` 上下文；普通模式带附件时在 `commit` 后写入持久化「附件费用风险提示」步骤；拦截前失败由 `uncommittedSends` 机制恢复草稿与暂存附件（暂存磁盘文件未被 `commit` 删除）。
- `BudgetChoiceDialog` 对 `NO_UPPER_BOUND_STRICT` 显示专属「严格预算保护：已在上传前暂停」说明，隐藏对当前附件无用的「缩减范围」和「本次追加预算」按钮，只留「关闭」。

**用户给定的 5 条验收标准逐条实测结果**（全部通过，测试方法可点击跳转源码）：

| 验收场景 | 预期结果 | 对应测试方法与实测结果 |
| :--- | :--- | :--- |
| 严格模式发送无法估算的文档 | HTTP 请求数为 0 | [`StrictAttachmentBudgetInstrumentedTest.strictModeBlocksNewDocumentBeforeUploadAndRestoresDraftAndAttachments`](app/src/androidTest/java/com/example/dalyoko/harness/StrictAttachmentBudgetInstrumentedTest.kt) + JVM `UsageIntegrityTest.strictModeStopsBeforeDocumentUpload`：全链路 `ChatViewModel → TaskCoordinator` 拦截，**本地 HTTP 服务器收到请求数 = 0**（修复前为 1），模型 Provider 调用次数 = 0，`commit` 未执行，账单无新增行；修复后通过 |
| 严格模式复用未知用量的远程附件 | 暂停模型调用 | [`strictModeBlocksHistoricalRemoteFileReuseBeforeAnyModelCall`](app/src/androidTest/java/com/example/dalyoko/harness/StrictAttachmentBudgetInstrumentedTest.kt) + JVM `strictModeStopsRemoteFileAndImageBeforeModelCall`：预置 `remoteFileId` 且已在 `RemoteFileScopeRegistry` 登记可复用的附件，严格模式下模型调用 **0 次**、HTTP **0 次**，抛 `NO_UPPER_BOUND_STRICT`；修复后通过 |
| 严格模式发送纯文本 | 预算充足时正常发送 | [`strictModeAllowsPlainTextWhenPriceAndBudgetSufficient`](app/src/androidTest/java/com/example/dalyoko/harness/StrictAttachmentBudgetInstrumentedTest.kt)：严格模式 + 已配价格规则 + 充足预算下发纯文本，本地服务器收到 **1 次** `/chat/completions`（0 次 `/files`），SSE 回复落库、任务结果 `COMPLETED`；通过 |
| 普通模式发送附件 | 正常发送并提示费用风险 | [`normalModeUploadsDocumentSendsAndShowsAttachmentCostRiskWarning`](app/src/androidTest/java/com/example/dalyoko/harness/StrictAttachmentBudgetInstrumentedTest.kt) + JVM 普通上传测试：本地服务器恰好收到 **1 次 `/files` 上传 + 1 次 `/chat/completions` 模型请求**，模型请求体包含上传返回的 `file_id`，附件行回写 `remoteFileId`；任务步骤含「附件费用风险提示（…可能超出本地预估…）」且 `attachmentCostWarnings` 发出、**不弹**预算中断框；通过 |
| 预算检查失败 | 草稿、附件均不丢失 | [`strictModeBlocksNewDocumentBeforeUploadAndRestoresDraftAndAttachments`](app/src/androidTest/java/com/example/dalyoko/harness/StrictAttachmentBudgetInstrumentedTest.kt)（严格预算失败）与 [`budgetFailureInNormalModePreservesDraftStagedAttachmentsAndDiskFile`](app/src/androidTest/java/com/example/dalyoko/harness/StrictAttachmentBudgetInstrumentedTest.kt)（普通模式日预算耗尽失败）：两者均验证**输入框草稿文字逐字恢复、暂存附件列表恢复、磁盘暂存文件仍存在且未删、无半截用户消息落库**、提示信息含暂停原因；通过 |

同时补充了弹窗与示例验收测试（[`StrictAttachmentBudgetUiAndExampleInstrumentedTest.kt`](app/src/androidTest/java/com/example/dalyoko/harness/StrictAttachmentBudgetUiAndExampleInstrumentedTest.kt)）：
- `strictUnboundedDialogShowsSpecificGuidanceWithoutMisleadingShrinkOrTopUp`：验证专属弹窗文案、无误导按钮、「关闭」回调正常；
- `readmeExampleZipImportsTwoConversationsAndBranchesCleanly`：直接读取打包进测试 APK 的 `sample-deepseek-export.zip`（与 [`examples/sample-deepseek-export.zip`](examples/sample-deepseek-export.zip) 由同一脚本字节级同步生成），用真实 `DeepSeekExportImporter` 导入内存库，断言 **2 会话、10 条消息、0 失败、拉乌尔定律会话 2 个叶分支、当前分支 4 条、跨分支父子 `parentId` 精确对应源消息 102/101**。保证 README 写的示例预期结果就是测试跑出来的结果。

### 5.3 干净全量验证结果（在待提交代码树上实跑）

本轮提交前，先临时移除了本地未完成的后续开发脚手架（未纳入本次提交），确保下表数字与推送到 GitHub 的代码树**一一对应**。构建参数：JDK（JBR）25、Gradle 9.6.0 `--offline`、`-Xmx2560m --max-workers=2`；设备测试在 Pixel 7 API 36（Android 16，x86_64，2 GB RAM / 2 核）模拟器上运行，正式包 `com.example.dalyoko` 从未被覆盖安装。

- **JVM 单元测试全量**（`:app:testDebugUnitTest`，清理旧 XML 后全新执行）：
  **266 项测试，覆盖 48 个测试类，0 失败、0 错误、2 项条件跳过**（2 项跳过为项目既有的需显式开启外部条件测试，非失败），耗时 38.3 s。
- **静态检查 Lint**（`:app:lintDebug`）：
  **0 Error（Fatal 0）、40 Warning、1 Hint**——与上一轮既有基线完全一致，本轮改动零新增 Lint 警告，既有 40 个警告主要为依赖版本提示与项目既有提示项。
- **隔离包仪器测试全量**（每个测试类独立通过 `adb shell am instrument` 运行，逐类记录原始输出并交叉核对启动数与通过/跳过/失败数）：

  **55 个测试类、279 个测试方法全部执行并通过（279/279），0 失败、0 错误、0 跳过**。每个测试类用一次独立的 `am instrument` 进程运行（隔离性更好，且全部源码中 279 个 `@Test` 方法均已逐一对应核对无遗漏），测试期间已停止 Gradle 守护进程以保证模拟器内存充足，全部 55 类累计耗时 **342.9 s（约 5.7 分钟）**。其中包含本轮新增的 7 个仪器测试方法，以及既有百万字级全链路合成演练 `V84MillionCharStressDrillInstrumentedTest`（1,100,000 字正文跨编辑、压缩、备份恢复与自检，本轮再次通过，单测内部计时约 9.0 s）。
- **数据库迁移专项**：`DatabaseMigrationTest` **10/10** + `MigrationMatrixInstrumentedTest` **5/5**，合计 **15/15 通过、0 失败**（覆盖从 v1–v10 各版本数据库起点非破坏升级至 Room v11、哈希回填与重复启动幂等）。
- **新目录可复现校验（已实跑通过）**：按作业「按 README 在新的目录中安装和运行过」要求，提交后用 `git archive HEAD` 把纯净提交树导出到全新短路径目录 `D:\tmp\dalyoko-fresh`（不含任何本机未提交文件与 `local.properties`），仅写入 `sdk.dir=D:/Android/Sdk` 后离线执行 `gradlew.bat :app:assembleDebug :app:testDebugUnitTest`：**一次成功（exit 0，耗时 32.7 s）**，产出的正式 debug APK 经 `aapt dump badging` 核验包名为 `com.example.dalyoko`（`versionName "1.0"`，大小 24,421,715 字节，仅做编译验证未安装到任何设备），全新目录 JVM 单测同样为 **266 项通过（0 失败、0 错误、2 项条件跳过）**。

### 5.4 代表性边界与异常用例（既有测试 + 本轮测试）

| 边界 / 异常输入 | 系统行为 | 验证位置 |
| :--- | :--- | :--- |
| 严格模式模型未配置价格 | 抛 `UNPRICED_STRICT` 在 HTTP 前拦截（若输入无界则优先抛 `NO_UPPER_BOUND_STRICT`） | `BudgetGateHttpTest` / `UsageIntegrityTest` |
| 模型返回缺失一侧 token、负数、非数字或相互矛盾的 `usage` | `UsageParser` 拒绝解析返回 `null`，账本进入 `PENDING_REVIEW` 且预留不释放，绝不按 ¥0 结算 | `UsageIntegrityTest` |
| Anthropic 流式缺 `message_start`/`message_delta` usage 或首包 output 非最终值 | 不虚构免费回复，保留 `PENDING_REVIEW`；缓存命中/创建输入计入 `prompt_tokens` 一次且不重复计费 | `UsageIntegrityTest`（本轮合入审查修复） |
| 追加预算输入 `Long.MAX_VALUE` 或天文数字 | `Math.addExact` / `BigDecimal.longValueExact` 溢出抛错被拦截，原预算池额度不变 | `UsageIntegrityTest.tooLargeTopUpDoesNotCorruptPool` |
| 极端 token 数结算溢出 `ArithmeticException` | 回复正文正常返回给用户，账本转 `PENDING_REVIEW` 继续占用预算保护 | `UsageIntegrityTest.extremeUsageDoesNotLoseTheReply` |
| 父链成环或指针损坏 | `reconstructPath` / `reconstructBranchPath` 用 `HashSet visited` 检测环并安全终止 | `HarnessRepository` / `BranchCompare` 测试 |
| LCS 中段超过 20 万格（分支对比）或 40 万格（试做分段） | 走回退标注/回退分段，保证内存与耗时上界，不卡死手机 | `diffTextLines` / `TrialSegments` 测试 |
| 删除含费用的会话 | 费用账本记录不随会话删除而清空（防止通过删对话「重置预算」） | `UsageLedgerSection` 与预算账本测试 |
| 未打包附件的 `PARTIAL` 备份或篡改/孤儿附件备份 | 备份明确标 `PARTIAL` 并列缺失清单；篡改 SHA-256 或引用一致性校验失败时恢复在写入前被拒绝 | `DalyokoBackupEngine` 与备份恢复仪器测试 |

---

## 六、局限与改进

我们不把「测试全过」等同于「产品在所有真实场景已完美」。以下是当前真实已知局限与计划改进方向：

1. **真实付费 API 一致性未由自动化实测**：所有模型请求验证均基于 MockWebServer / 本地回环 HTTP 与假 Provider 模拟 OpenAI/Anthropic/DeepSeek 响应格式。真实服务商的流式分片节奏、真实 `file_id` 文档解析 token 量、真实账单扣费与缓存命中率尚未由自动化代理调用真实付费 API 验证（避免未经授权产生费用）。
2. **物理 ARM64 手机长期运行未由自动化验证**：本轮与既往全量测试主要在 x86_64 模拟器上完成。真机后台被杀恢复、厂商省电策略对定时调度/长流式连接的影响、ARM64 专属原生库表现仍需真机长测。
3. **严格预算对「图片/文档无界输入」采取保守拦截策略**：严格模式目前把远程 `file_id` 和图片统一视为无法可靠预估上界（宁可拦下让用户确认也不冒险外发），因此严格模式下不能带图片/文档直发——这是有意的安全取舍。后续若服务商提供文档预解析 token 计费接口或可信图片 token 公式，可改为「估算上界 + 超额截断输出」的精细模式。
4. **多次压缩后的长期语义记忆尚未证明**：已有百万字级合成演练验证了**分片输入覆盖完整、消息树与附件存储/恢复无丢失、预算与并发状态不崩**；但「经过 5 次、10 次模型摘要压缩后关键旧事实修订是否仍准确记住」需要专门的长上下文评测题库与真实模型评估，目前尚未完成有效质量证明。
5. **分支对比 LCS 超阈值退化**：超过 20 万 DP 格时 `diffTextLines` 不再输出最小行级 diff（直接左右整段标注），超长文本的视觉 diff 可读性会下降；后续可换用 Myers O(ND) 差分算法在保持线性内存的同时获得更细的编辑脚本。
6. **部分跨模块一致性与发送安全项仍待打磨**（代码审查已定位，非本轮修复范围，如实披露）：
   - 普通短发送默认自动准入直发，尚未对所有高风险场景（带附件、长上下文、切换服务商、跨分支引用）强制弹出完整发送前复核卡；
   - 试做会话的跨会话来源父节点关系与备份「父节点须属于同一会话」校验存在规则冲突风险，需引入独立来源字段并做非破坏迁移；
   - 持久任务与 A/B 试做部分执行路径的环境冻结（服务商端点、演示状态、预算池、权限版本）仍需统一到完整发送快照；
   - 队列连续多条消息的锚点推进、离开聊天页后普通队列自动续发的应用级托管、输出达到 `max_tokens` 截断时的「已截断」状态提示仍可加强。
7. **备份覆盖范围**：`.dalyoko` 是「聊天记录完整备份」，还不是整个 AI 工作台（工作区文件、技能、费用账本、任务调度、全部偏好）的整机迁移包；加密备份与备份健康卡片属于后续规划，当前版本未提供密码加密导出，用户应自行妥善保管 `.dalyoko` 文件（正文中粘贴过的密钥不会被自动抹除）。
8. **应用构建版本号**：为保持课程提交源码与既有包兼容，当前 `app/build.gradle.kts` 的 `versionCode = 1`、`versionName = "1.0"`，正式版本管理采用 Git commit 与里程碑说明；GitHub 上已有的 Release `v8.3-room11` 是较早 V8.3 里程碑的留档安装包，**不包含**此后修复（含本轮严格预算修复与账本加固）。评阅或自用最新修复请按第三节从 `main` 源码构建。

---

## 七、来源与 AI 使用声明

本项目在开发过程中**使用了 AI 工具与智能体协作**。按课程要求如实声明如下（个人姓名与院系信息按作业要求填写在 Canvas PDF 主文档中，公开仓库不重复公开个人姓名）：

```text
使用工具：Kimi（Moonshot AI，主要承担早期至中期的主体代码生成与功能迭代）、Qoder 智能体（Qoder IDE 内编程智能体，承担调试、测试编写与执行、架构加固、性能与文档整理，以及本轮严格预算修复和 README 编写）、ChatGPT（作为外部方案与代码审查助手，负责多轮开发任务书、架构约定与 Bug 审查清单）。
参与环节：需求梳理与产品边界讨论、版本路线拆解、核心代码生成与多轮修改、测试用例与故障注入脚本编写、编译与仪器测试执行、代码审查与缺陷复现定位、项目文档整理。各智能体产出的代码均通过编译、JVM 单元测试与模拟器仪器测试后才合入提交。
本人完成的设计、修改与判断：本人负责选题与真实需求定义（把自己的 DeepSeek 长聊天记录导入手机继续聊、控制每月 API 花费、处理化学/理工学习资料）、明确产品边界（只做手机端原生工具，不做角色陪伴/酒馆/桌宠，不做电脑端联动）、拍板关键取舍与不可逾越的安全底线（保留原包名 com.example.dalyoko 与非破坏数据库升级以保住已有数据；编辑重试必须保留旧分支；删除会话不得清空费用账本；严格预算下宁可拦截也不先上传附件；第三方测试只用隔离包名绝不覆盖正式数据）。本人根据在模拟器和真机上的实际试用反馈推动交互改进（如 LaTeX 公式显示与对齐、列表回弹、文件路径打开与「另存为」导出位置、减少每发一条消息都弹确认框改为自动准入等），阅读并核对核心模块（消息树、预算门控、LCS diff、任务协调器）的实现逻辑与测试结果，对本轮优先修复的严格预算附件外发问题拍板优先级、验收标准与 GitHub 仓库交付范围。
验证方法及结果：本人通过自动化测试报告（JUnit4 XML、Gradle 测试结果、Lint 报告）、独立审查助手的本地模拟服务器复现、以及本人在模拟器/手机上的离线演示与导入走查来独立验证结果；要求重要修复必须「先复现失败（RED），修复后测试转绿（GREEN）」，并对照验收标准逐条核对（如严格预算下本地 HTTP 计数必须为 0、草稿与附件必须恢复）。本轮实测 JVM 全量 266 项通过（0 失败 0 错误，2 项条件跳过）、隔离仪器测试全部通过、迁移测试通过、Lint 0 Error（详见第五节）。
代表性协作案例或记录位置（如有）：
  1. 严格预算附件提前上传 P0 缺陷的协作闭环（对应本提交）：外部审查 AI 用本地模拟服务器复现「预期 0 次上传、实际 1 次」，指出 TaskCoordinator 上传早于预算门控与 hasUnboundedInput 未传参；本人决定将其列为最高优先级交给编程智能体实现，编程智能体先补测试跑出 RED（预期 0 实得 1、NO_UPPER_BOUND_STRICT 错成 UNPRICED_STRICT），再把预检查前移到 commit 与上传之前，并用 uncommittedSends 恢复草稿附件，最终 5 条验收标准全部通过。
  2. 非破坏迁移与备份一致性演进（Git 历史可查）：早期备份在跨表引用与附件变更时出现过一致性问题，经过多轮讨论后本人明确「宁可校验失败拒绝恢复，也不静默丢消息或覆盖用户数据」，推动改为单事务快照 + 回读 SHA-256 + 恢复前引用校验，并支持独立副本恢复保留用户当前库。
  3. 权限与撤销安全收敛（V5/V8 相关提交可查）：从早期「确认框写了提示但工具实际放行」等不一致问题出发，逐步收敛为一份 ExecutionPolicy 同时约束界面声明、工具下发与执行层硬拦截，并为文件写入加写前快照与回滚哈希比对。
  （注：含账号与私有上下文的原始 AI 对话截图由本人去敏后附在 Canvas PDF 主文档中；本公开仓库不放聊天账号截图。具体版本演进对应的 commit 可通过本仓库 git log 查证。）
引用与复用的外部资源：
  - Android / Jetpack 官方组件（Activity Compose、Compose BOM / Material3、Navigation Compose、Room、Lifecycle / ViewModel、DataStore Preferences 等，Apache License 2.0）与 Android 系统框架 `JobScheduler`：https://developer.android.com/jetpack
  - Kotlin 与 kotlinx.serialization（Apache License 2.0）：https://github.com/Kotlin/kotlinx.serialization
  - OkHttp 4（Square，Apache License 2.0）：https://square.github.io/okhttp/
  - KaTeX 0.16.22（MIT License，公式离线渲染静态资源已原样内置于 app/src/main/assets/katex/，其 LICENSE 与 provenance.json 一并保留）：https://github.com/KaTeX/KaTeX
  - Gradle 与 Android Gradle Plugin（Apache License 2.0）：https://gradle.org/ 、https://developer.android.com/build
  - API 协议文档参考（仅按公开协议格式构造请求与解析响应）：DeepSeek 开放平台文档 https://api-docs.deepseek.com/ 、Anthropic Messages API 文档 https://docs.anthropic.com/ 、OpenAI API 文档 https://platform.openai.com/docs
  - 架构对比调研参考：DSH-GO（https://github.com/ccch1mneyyy/dsh-Go ，GPL 系列开源客户端）。本项目未复制或内嵌 DSH-GO 的 Flutter/Dart 源码，也未内嵌其内置的 DSH Node 运行时，仅在产品定位与导入格式支持上作过源码调研对比；核心 Agent 循环、消息树与预算/试做模块均为本仓库自研 Kotlin 实现。
  - 课程作业要求参考：闫宏飞老师《课程大作业说明及评分标准》（assignmentP.md，2026 秋季），本 README 结构按其中「五、3. README 内容清单」组织。
  - 除上述明确列出的开源库与协议参考外，项目业务源码未直接搬运其他完整项目代码；本项目原创代码按根目录 MIT License 开源（第三方组件仍遵循其各自许可证）。
```

### Canvas 提交材料对照提示（供提交者本人核对）

按作业说明 `assignmentP.md` 第五节，Canvas 需提交三样东西，本仓库对应关系如下：

1. **PDF 主文档**：需包含姓名、院系、项目名称（DALYOKO）、GitHub 仓库链接（<https://github.com/Elhsin-Karte/DALYOKO>）、项目核心截图（可从 `docs/screenshots/` 选取或本人实拍）、README 主要内容、评阅对应的最终 **Git commit SHA**，以及 1–3 个体现本人判断与改进的 AI 协作案例截图（请从本人聊天记录中去敏截取）。
2. **原始文档附件**：PDF 对应的 `.md`（或 `.docx`）源文件。
3. **可评阅的项目版本**：确保评阅者能访问公开仓库 `Elhsin-Karte/DALYOKO`，且 README 中的安装步骤、示例 ZIP 与截图链接在该 commit 下均可直接打开使用。
