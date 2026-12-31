# 扩展中心 v1（本机纯文本技能模板）设计与验证说明

> 分支：`feature/skill-marketplace`（独立开发分支；课程评阅冻结分支 `main` 保持 `8f27c8eb4ebd3f54fc94cb53bdd594e1a0588aa6` 不变）。
> 依据：`debug_antigravity.md`（核对至 v4，SHA-256 前缀 `84487c5dc679`）第 7 节「扩展中心」首版范围与 §7.5 验收清单；同时对用户本机安装的 DeepSeek Harness 桌面版 `0.2.2-rc.5`（`app.asar` 内 `dsh/node_modules/@deepseek-ai/*` MIT 源码）做了只读核对。

## 1. 首版做什么、不做什么

- **内置 3 个自写中文纯文本模板**（随 APK `assets/extensions/bundled_extensions_v1.json` 发布，按钮为「添加」而非「下载」）：
  - 项目交接 `/dk-handoff`（`dalyoko.handoff`）：按已确认决定、未完成事项、待核实信息分组，材料没有的标「未知」。
  - 错题复盘 `/dk-study`（`dalyoko.study`）：先定位出错步骤，再给提示和一道自测题；未给作答时先询问。
  - 需求验收 `/dk-check`（`dalyoko.check`）：输出可检查条件、失败例子和未明确前提；不宣称已执行测试。
- **交互入口**：侧栏「工作区文件」下方新增「扩展中心」→ 独立 `extensions` 路由 → `ExtensionCenterScreen`。首屏标明「本机技能 · 仅提供文字模板」，含「发现 / 已添加」两个页签、搜索、详情（作者、版本、来源、完整正文、标明「预置示例」的固定输入输出示例、可用范围与费用说明、纯本地拼接预览、启停/复核/移除）。
- **首版明确不做**：在线商店/远程目录源、账号后台、评分评论、npm/Git Bundle 安装、JS/Cordis/Host/Web 插件运行、本地命令 MCP、AI 归纳工坊（第 8 节）。第 7.6 节的本地导入、在线目录、Format 1 桥接与原生/远程 MCP 工具留待后续阶段。

## 2. 数据格式与严格校验（`ExtensionCatalogParser`）

- 目录格式为 DALYOKO 自有 JSON（`schemaVersion: 1` + `items[]`），与 DSH Format 1 市场索引分开，**不交给 DSH/pnpm 安装器**。`minHostApi` 是手机扩展接口版本（当前宿主 `HOST_API = 1`），与 Android API、应用版本号和 DSH 版本分开。
- 字段白名单：`id, version, minHostApi, kind, title, author, category, command, description, body, exampleArgs, exampleInput, exampleOutput`。白名单之外的任何字段（包括 `script`、`shell`、`commandLine`、`url`、`permissions`、`tools`、`entry` 等）一律拒绝。
- 上限与约束：原始字节 ≤ 512 KiB、≤ 100 项、单项正文 1～12,000 字符（12,000 通过、12,001 抛错且不截断）；`kind` 只接受 `"prompt"`；`id` 为小写命名空间（如 `dalyoko.handoff`）且不可重复；`version` 为精确 SemVer（允许预发布，拒绝 `v1.0`/`01.0.0` 等）；`command` 为 `dk-` 加小写字母/数字/连字符且总长 ≤ 40、后缀至少含一个字母或数字；`minHostApi` 为 JSON 整数（字符串 `"1"` 拒绝）。
- `minHostApi > HOST_API` 的条目格式合法（详情页可查看原因与移除），但仓库状态机将其标为 `HOST_UNSUPPORTED`，`enable` 拒绝、绝不参与运行。

## 3. 存储、状态机与环境隔离（`ExtensionRepository`）

- 使用**独立 Preferences DataStore 文件 `dalyoko_extensions`**（不写入 `dalyoko_settings`），键为 `环境(demo/real) + 工作区根路径 + 扩展 ID` 的哈希命名空间 + 扩展 ID，值为 `addedVersion|bodySha256|minHostApi|enabledIntent`。
- 完整迁移只导出 `SettingsStore` 的 13 个固定白名单键（`FullMigrationEngine.WHITELIST_PREF_KEYS` 未新增任何键），也不导出 `dalyoko_extensions` 文件；因此跨机恢复后扩展默认回到 `未添加（未启用）`，需用户手动重新启用。状态从不写入 Room 表，也不写入工作区 `skills/` 目录。
- 状态机：`未添加 → 已添加未启用 → 已启用`；停用回 `已添加未启用`，移除回 `未添加`（移除只删该扩展的一个键，不删其他扩展或其他 DataStore 键，更不动历史消息、用户技能、工作区文件或账本）。
- **升级需复核**：已添加记录的 `version` / 正文 SHA-256 / `minHostApi` 任一项与当前目录不一致（或本地记录损坏）→ 状态为 `需复核`，**即使之前启用意愿为 true，`enabledEffective` 也为 false 并阻止运行**；「确认已复核」更新确认摘要后按原启用意愿恢复（原意愿为关闭则复核后仍不开启）。明确区分「已保存启用意愿」与「当前确实可用」。
- **重名保护（不区分大小写）**：启用时检查内置斜杠命令、当前环境工作区 `skills/` 用户技能、其他已添加且启用意愿为 true 的扩展；冲突则拒绝本次启用、保留已有命令。`SlashCommandCatalog` 中顺序固定为「内置命令 → 用户技能 → 已启用扩展模板」，解析 `/命令` 时用户技能永远优先于市场扩展。

## 4. 命令分流、复核预览与权限封顶

- **`/` 联想**：只有当前环境 `enabledEffective == true` 且无重名冲突的扩展才出现在 `/` 联想中，显示为 `扩展模板 · 标题`，并给 `SlashCommand` 增加 `extensionId` 字段与 `skillName` 区分（停用立即从联想消失）。`matching` / `parse` 新增的 `extensions` 参数默认 `emptyList()`，不传时行为与旧版完全一致。
- **在 `runSlash` 清草稿之前与 `prepare` 之前分流**：
  - `ChatScreen.runSlash` 第一行先判断 `cmd.extensionId != null` 调 `vm.runExtensionCommand(...)` 并返回，**不执行 `vm.draft.value = ""`**。
  - 输入文本以 `/dk-` 开头（含大小写变体、`/dk-` 空后缀）被 `isReservedMarketInput` 识别为市场保留命名空间：Send 按钮走 `vm.runExtensionSlashText(...)`；`ChatViewModel` 的 `prepare`（非编辑/重试）、`enqueueDraft`、`steerDraft`、`interruptAndSendDraft` 四个入口也都有 `/dk-` 兜底守卫，**任何路径都不会把 `/dk-` 命令当普通文字外发、排队、插话或打断当前任务，也不会清空原输入草稿**。
  - 未添加、已停用、需复核或拼错的 `/dk-` 命令只给出中文原因并留在本地输入框。
- **不可变 `PreparedPrompt`**：绑定 `extensionId`、`version`、`bodySha256`、`minHostApi`、`environment(demo/real)`、`demoMode`、`workspaceKey`、`conversationId`、`branchLeafId`、`providerProfileId`、`model`、预览时 `originalDraft`、`args`、`expandedText`。确认时逐项实时重查（15 项失效条件），任一不符即作废旧预览、删未发快照、保留原草稿与 0 请求。确认函数同步先清空 `pendingExtensionPrompt` 与 `pendingReview` 并用 `AtomicBoolean` 防重入，**双击确认最多发起一次 `coordinator.start`**。
- **严格复核卡与预算**：扩展预览**无条件**进入 `pendingReview`（复用 `SendReviewDialog`，不走 `highRiskReviewReasons` 过滤，保证纯文本短模板也必须先复核）；`reasons` 明确写出「用户选用的模板：名称（版本，命令）」、来源、「模板本身免费，发送后可能产生模型费用；提交的模板会成为本轮聊天记录」、CHAT 封顶说明以及当前暂不可确认原因。`SendReviewDialog` 本次提问改为渲染完整 `plan.user.content`（去掉原先 `.take(200)` 截断，保留 `"本次提问："` 前缀与全部原有测试锚点）。
- **快照与估算一致性**：展开后的文本经 `planTurn` 构造 `TurnPlan` 后由 `toExtensionTurnPlan` 封顶，调 `snapshotManager.createFromPlan(plan, ensureBudgetPool = false)` 创建快照（内部用同一 `buildReadOnlyRequestProjection` + `previewEstimate` 估算 `estimatedInputTokens` / `estimatedCostMicros`）。预览阶段不新建预算池行，因此预览/取消 **0 新预算池、0 新账本行、0 模型调用、0 网络请求**。确认时才经 `admitAndStart(..., fromQueue = false)` 复用既有准入与直发路径（保留内存 `TurnPlan` 上的 `toolWhitelist` / `permissionCeiling` 字段），`budgetPoolKey` 为 `task:user:<本轮user消息ID>`，费用归属原逻辑任务。
- **权限与工具 4 层封顶**（在 `TurnPlan` 上直接构造，原始 `original` 与规范化 `normalized` 字段一致）：
  - `taskMode = false`、`permissionMode = CHAT`、`permissionCeiling = CHAT` → `ExecutionPolicy.effectiveMode = CHAT`、`systemPromptAllowed() = false`（无系统任务提示、无 `AGENTS.md`、无 `<available-skills>`），`isToolExposed` 对所有工具为 false。
  - `toolWhitelist = emptySet()`（非 `null`）→ `TaskCoordinator` 的 `scopedCandidates` 为空、`ToolRegistry` 为空、`visibleToolNames` 为空、`ApprovalHandler` 白名单检查为 false。即使假模型主动请求 `files_write`/`web_fetch`/`terminal_run`，工具声明列表仍为空且实际执行次数为 0；全局权限设置不被修改。
  - `includeFiles = false` + `selectedAttachmentIds = emptySet()` + `files = emptyList()` → 任何历史或检查点附件都不会混入 `selectedFiles` 与快照附件清单；预览前若输入框有暂存附件、会话有排队消息、跨分支引用、或处于试做会话，则明确说明原因并禁用/拦截确认，绝不自动移除附件或改权限。`fromQueue = false` 直发不经过会丢白名单的 `buildPlanForSnapshot` 队列重建。
- **超预算拦截**：`evaluateExtensionBudget` 在预览与确认前按 `BudgetGate` 同口径检查（请求次数达上限、池/日剩余 ≤ 0、严格模式未定价、`inputUpper >= min(池剩余, 日剩余)` 均拦截，`inputUpper` 由同一 `PriceCalculator.inputUpperCnyMicros(rule, estimate.upperInputTokens)` 计算）。不足时在 `coordinator.start` 之前拦截并保留原草稿，底层 `BudgetGate.reservePermit` 原子预留仍是执行期最后防线。
- **取消与移除提示**：取消复核删除未发送快照行，`draft` 与 `staged` 完全不动。移除对话框与详情页明确告知「不删除历史消息/用户技能/文件/账本，已发送的模板文字仍保留在聊天记录中、后续可能随上下文再次发送」。

## 5. 与 DSH 源码核对后的取舍

只读核对了本机 DSH `0.2.2-rc.5` 的 MIT 源码（`dsh-skill`、`dsh-skill-filesystem`、`dsh-tool-skill`、`dsh-plugin-market-index`、`dsh-official-bundles`）：

- DSH 用户显式 `/name` 技能将正文渲染为 `<skill_content>` 并以 **user 角色消息**注入（`source.form = 'instructions'`），用户补充参数放在包装之外，不作为 system prompt——本实现与其一致（正文放 user 消息固定分隔段，补充要求独立段拼在后方）。
- DSH 原生 `dsh-tool-skill` 会向模型注入 `<available_skills>` 目录消息并注册模型侧 `skill` 工具；**扩展中心刻意不采用这套模型侧目录注入**（市场技能 `modelInvocable` 语义等价于 false），从而保证普通对话新增字符为 0、安装几十项模板也不会污染每次请求。
- DSH 对未知或停用的 `/name` 会当作普通散文继续发送；扩展中心对保留的 `/dk-` 命名空间**故意更严格**：一律本地拦截并保留草稿，绝不落入普通发送。
- DSH 真实 Format 1 顶层为 `format: 1`、`title: LocalizedText`（对象须含 `en`）、`metadata`（声明 category/label/sortKey ID）和 `plugins[]`（`metadata.labels` 引用已声明 ID，`versions[]` 的 `source` 是 npm/git 坐标，`marketInstallTarget` 产出 `pnpm add` 串）。这印证了 Format 1 桥接只能做「只读展示 + 对明确可用的纯文本子集导入」，不能直接把 npm/git 条目当手机可执行包。后续桥接时字段以真实源码（`types.ts` / `index.ts`）为准。
- 许可证：上述 DSH 包均为 MIT（`Copyright (c) 2026 DeepSeek`）。本实现未复制 DSH TypeScript 代码，全部用 Kotlin/Compose 自写，内置 3 篇模板正文与预置示例均为自写中文内容；未复制 `dsh-Go`（AGPL-3.0）代码。

## 6. 测试与证据记录

- **现有 API 行为复现 RED（测试源码 RED→GREEN 逐字节一致，SHA-256 已记录）**：
  - JVM `ExtensionBundledAssetRedJvmTest`（1 项）：未改代码时因资产缺失抛 `AssertionError`。
  - androidTest `ExtensionMarketExistingApiRedTest`（5 项）：未改代码时 5 项全部业务断言失败（`/dk-` 被 `prepare` 当普通文本发出 1 次、入队静默清空草稿、运行中插话清空草稿、打断并发送清空草稿并停任务、APK 内缺目录资产），`crashed=False`。
  - Compose UI `ExtensionReviewFullTextUiRedTest`（1 项）：未改代码 `SendReviewDialog` 截断到 200 字导致末尾标记 `assertExists` 失败，`crashed=False`。
  - 合计 **7 项真实断言 RED（0 进程崩溃、0 超时）**，实现后 3 个测试文件 SHA-256 保持不变、同一测试源码在 GREEN 下全部通过。测试夹具在早期 RED 前的编译修正（JUnit4 `fail()` 返回 `Unit` 改 `throw AssertionError`、Compose `assertExists` 成员函数导入、`MessageEntity.createdAt` 必填）均如实记录，未把编译失败算成 RED。
- **新抽离组件 seam / 流程 / UI 测试**（新类未实现前编译期不可独立调用，不冒充断言 RED）：
  - JVM：`ExtensionCatalogAndRepoJvmTest`（8 项）、`ExtensionPromptPlannerAndSlashJvmTest`（6 项）。
  - 仪器端到端：`ExtensionSection75AcceptanceInstrumentedTest`（10 项，覆盖 §7.5 全部 8 类场景；其中 2 项使用真实 `DeepSeekApi` + `127.0.0.1` 回环 HTTP SSE + 真实 `BudgetGate` 与 Room 账本，验证超预算 0 HTTP 请求、0 新增账本行且草稿保留，以及正常发送预览/HTTP/账本同一模型同一内容且工具声明为 0）。
  - Compose UI：`ExtensionCenterUiInstrumentedTest`（2 项）。
  - 诚实说明：`ExtensionSection75AcceptanceInstrumentedTest` 与 `ExtensionPromptPlannerAndSlashJvmTest` 首轮一次全过；`ExtensionCatalogAndRepoJvmTest` 与 `ExtensionCenterUiInstrumentedTest` 在生产代码零改动前提下各修正了测试夹具自身的两处写法（漏写 `.parse()` 调用、漏写重新 `add`、匹配「下载」子串误命中「无需下载」文案、抽屉项无滚动父容器无需 `performScrollTo`），对应 `firstPassAllGreenOnFinalCode=False`（指测试夹具迭代，非生产修复迭代）。
- **Lint 与平台小坑闭环**：预览本地 `lintDebug` 首轮发现 2 处 `ByteOrderMark` Error（`removePrefix` 内嵌了字面不可见 U+FEFF 字符），改为转义写法 `"\uFEFF"` 后 `lintDebug` 0 Error（新增源码 0 个新增 Warning）。
- **真实模拟器截图**：已在 Pixel 7 API 36（`swiftshader_indirect`）隔离包上走通「侧栏扩展中心 → 发现列表 → 详情 → 添加（验证默认已添加未启用）→ 启用 → 预置示例 → 返回聊天输入 `/dk` 弹出扩展模板联想」，5 张截图保存在本地 gitignored 证据目录 `app/build/manual/overnight-2026-12-25/abc-execution/logs/ext-s7/screenshots/` 并已逐张目检，全程未向模型发送任何请求。

## 7. 已知限制

1. 首版只支持普通会话空闲纯文字聊天；试做会话、存在跨分支引用或排队消息的会话、输入框已有暂存附件时会说明原因并保留现场，不支持一键带着这些状态发送（设计取舍，符合 §7.2.3）。
2. 从扩展中心详情页点「返回聊天使用」只回到聊天页并给出操作提示，不替用户改写当前输入框草稿；用户在输入框输入 `/dk-` 即可从联想中选择已启用模板。
3. 预览后修改输入框文字、切换分支/服务商/模型/演示环境、停用或升级模板都会使旧预览作废，需要重新触发一次预览（安全设计）。
4. 已发送的模板文字作为普通 user 消息保存在聊天记录里，后续普通对话仍可能把这段历史文字随上下文发送给模型（界面已明确说明，符合 §7.2.5）。
5. 未连接真实付费模型 API 做端到端对测（自动化仅用本地回环 HTTP 与假模型，遵守不擅自扣费边界）；未在 ARM64 物理真机上实测扩展中心页面。## 8. 分支最终干净全量验收结果（实测记录）

- **干净验证代码提交**：`6b6321e44f91866fe0b64f2567f32f32afa5f150`；`app/` 树 SHA `adaf40c1ef150cdd73d117ed4300b899a1c916b6`。记录本节的纯文档收尾提交仅改 `docs/extension-center-v1.md`，其 `app/` 树与干净验证提交逐字节相同；`main`（本地与 GitHub）始终为 `8f27c8eb4ebd3f54fc94cb53bdd594e1a0588aa6` 未做任何提交或推送。
- **干净 `git archive` 无构建缓存构建**（全新目录 `D:\tmp\dalyoko-ext-branch`，任务 `:app:testDebugUnitTest :app:assembleDebug :app:assembleRelease :app:lintDebug --no-build-cache`，构建后临时目录已删除）：
  - Gradle 退出码 **0**；Debug APK 与 Release APK 均生成成功（未安装任何正式包）。
  - JVM 单元测试：**371 项，失败 0、错误 0、跳过 2**（非跳过通过 369），共 **75 个** XML 测试套件（本报告脚本已解析全部 XML 求和核对一致）。
  - Android Lint：**0 Error / 34 Warning / 3 Hint**（与 `main` 冻结代码的 Lint 计数完全一致，零新增 Warning/Error）。
- **全量隔离仪器测试**（全新目录 `logs/ext-s7/full-instrumented-ext-branch/summary.json`，只操作 `.validation` 隔离包，每类前 `pm clear` + 独立 `am instrument` 进程，模拟器 `Pixel_7_API_36` 软件渲染 `swiftshader_indirect`）：
  - 测试类总数 **111 个类**（较 `main` 的 107 类净增本功能 4 个仪器测试类）；源码归属校验 `@Test` 声明共 **497 项**（较 `main` 的 479 项净增 18 项）。
  - **首轮一次通过 111/111 个类、497/497 项测试**（首轮失败类数 **0**，进入复跑类数 **0**，无需复跑；运行器恢复干预记录 `recoveryNotes` 为空）。
  - 最终覆盖 **111/111 类、497/497 项**；首轮与复跑严格按原统计字段记录，未把任何失败改写为通过。
- 本功能关键测试均包含在这次干净全量内并全部通过：3 个源码哈希未变的 RED→GREEN 测试类、§7.5 八场景端到端验收类 `ExtensionSection75AcceptanceInstrumentedTest`（含真实 `127.0.0.1` 回环 HTTP 与 `BudgetGate` 账本断言）、扩展中心 UI 测试类，以及 `main` 原有的全部回归测试（含 `V84SendReviewDialogUiInstrumentedTest`、`V87Wave2UiPolishInstrumentedTest` 等）。
- `debug_antigravity.md` 在最后收尾前复查仍为 **v4**（89,498 字节，SHA-256 前缀 `84487c5dc679`），无新增条目。
