# DALYOKO V8 实施与验收报告（Room v10，2026-12-27）

## 一、范围与老大任务书对照

用户明确指示「继续按照老大的意思干活！！！」。老大文档 `KIMI-DALYOKO-V7.1-V8.md` 第一、二节（V7.1）此前已完成并交付（`1c83c4a`），本次实施其**第三节 V8 方向**（原文标注「本轮不实施」仅针对当初 V7.1 那一轮）。全程遵守老大全局约束：

- 只修改 `D:\Android\DALYOKO`（未改 DALEKO、桌面 DSH、系统配置）；保留原生 Kotlin / Compose / Room 与 `targetSdk 37`、包名 `com.example.dalyoko`。
- **先写失败用例再实现（TDD）**；全程使用合成档案、离线演示、假 Provider 与合成 fixture；**未调用真实付费 API**，未读取私聊、密钥或真实用户工作区。
- **未增加任何设备权限**（AndroidManifest 未改动；三个检索工具均为应用私有工作区内的沙盒只读工具，不是系统权限）；零新增 Gradle 依赖；未卸载正式应用、未清正式库数据（仅 `adb install -r`）。
- 严格遵守老大「暂缓 Linux、跨应用控屏、插件市场和多代理扩张」：本批未做这些方向，子代理工具白名单与试做四工具白名单均保持原样。
- 本地提交保存变更，**未推送 GitHub**（等待用户决定是否上传）；电脑未关机；单代理开发。

### 老大第三节逐条落实情况

| 老大要求 | 实现与验证 |
|---|---|
| **目标：用户要两份文件，只生成一份时，任务必须显示「部分完成 · 1/2」，列出未交付项和原因。** | `RunAcceptanceManager.verifyRun` 计算交付项 `DELIVERED` 占比，1/2 时 `statusLabel` 精确等于 **`部分完成 · 1/2`**（琥珀色大字）。`RunAcceptanceSheet` 逐项列出未交付项名称与原因（如 `文件不存在或为空`、`内容条件未达标：缺少关键词 …`、`格式检查未通过原因`）；`ChatScreen` 输入框上方常驻可点击横幅「成果验收：部分完成 · 1/2 · 未交付 1 项（点击查看原因与补缺）」。隔离包纯 UI 实测两张截图已产出。 |
| **运行状态与成果验收独立保存** | `agent_runs.status`（运行状态）保持不变；新建 Room 独立表 `run_acceptance_specs`（验收总状态/标签/计数/确认参数快照）与 `run_expected_artifacts`（逐项验收状态、详情、实际版本哈希/大小、尝试指纹与失败计数、证据 JSON）。界面同屏显示 `运行状态（独立保存）：COMPLETED` 与 `部分完成 · 1/2`。 |
| **复用试做结果卡验证，按 `runId` 关联用户确认的预期成果、实际文件版本、格式与内容条件，以及可点击的证据** | 直接调用 V7 已有的 `TrialResultVerifier.checkFile(file, format)`（复用 PDF `PdfRenderer` 页数/文件头校验、CSV 列数一致性与引号校验、Markdown 围栏/UTF-8 校验），在其之上叠加用户确认的内容条件（`requiredSubstrings`、`minChars`）。`declareExpectations(..., userConfirmed = false)` 直接拒绝保存；每条记录保存 `actualSha256`、`actualSizeBytes` 与 `evidenceJson`（工作区文件路径 + 来源运行信息），界面提供可点击「打开证据」「打开方式」（调用既有 `WorkspaceFileActions.open/openWith`）。 |
| **文件可读不等于内容合格** | 测试 `readableFileDoesNotMeanContentQualifiedOrFormatValid`：存在且可读但缺关键词的文件判为 `CONTENT_UNQUALIFIED`（界面标签「内容不合格」）；存在且可读但列数不齐的 CSV 判为 `FORMAT_INVALID`（「格式不合格」）；伪 PDF 头判 `FORMAT_INVALID`；均不计入已交付。 |
| **外部应用编辑页已打开只能显示待用户确认** | 对 `deliveryChannel = EXTERNAL_APP` 的成果项：**即使目标文件已存在且内容/格式合格，只要未经用户确认就一律判为 `PENDING_USER_CONFIRM`（「待用户确认」）**。`markExternalPageOpened` 记录外部编辑页打开后仍保持待确认且原因注明「外部应用编辑页已打开，待用户确认交付」；`confirmExternalItem(false)` 仍保持待确认；只有用户显式点击「确认已交付」才转为 `DELIVERED`。 |
| **只补缺失项由用户触发** | `retryMissingItems(runId, userTriggered = true)`：非用户触发（`userTriggered = false`）直接 `require` 拒绝且 0 次模型调用；UI 只通过用户点击「只补缺失项」按钮触发。执行前再次本地核验，已 `DELIVERED` 的项和外部待确认项**绝不进入补缺列表**；且在 `TurnPlan` 新增 `writePathAllowlist` 并在 `TaskCoordinator` `ApprovalHandler` 前置硬拦截：补缺阶段任何指向未交付白名单之外路径的 `files_write`/`files_edit`（包括试图改写已交付文件）直接拒绝执行（测试实测已交付 `good.md` 逐字节未变、越界文件未生成、只写入了缺失的 `missing.csv`）。 |
| **沿用剩余预算、原服务商与权限** | 声明预期时自动捕获原 run 的 `budgetPoolKey`（取原 run 账本记录实际 poolKey，找不到再回退 `run:<runId>`）、原用户消息记录的 `provider`（原服务商 ID，而非当前活动服务商）、`model` 与原权限模式快照存入 `run_acceptance_specs`；补缺 `TurnPlan` 显式使用这些快照值。测试用真实 `TaskCoordinator` 在 `AttemptContextElement` 捕获到补缺运行使用的 `poolKey == "pool-orig"`、`providerProfileId == "orig_prof"`（原服务商）、`model == "orig-model"`、`permissionMode == auto_edit`（原权限模式；若为 ASK 则仍走原审批弹窗流程，不越权放行）。补缺的模型运行写入新 `runId`，不改写原 `runId` 的状态与记录。 |
| **相同参数连续两次失败且输入未变，停止并说明原因** | 每项独立记录 `consecutiveFailures` 与 `lastAttemptFingerprint`（指纹由服务商、模型、权限、原始输入 `inputSeed`、预期路径/格式/内容条件计算 SHA-256，不受上次残留半成品文件干扰）。未达标计数第 1 次失败记 1，第 2 次相同指纹失败记 2；此后相同指纹再次触发补缺时 `eligible` 为空，**不发起任何模型调用（`executed=false, stopped=true`）**，返回并展示明确原因「相同参数连续两次失败且输入未变……请修改预期要求或补充资料后再试」。用户修改预期要求或输入后指纹改变（且用户重新确认预期会重置失败计数），允许重新补缺。 |
| **默认本地验证，不额外调用模型** | `verifyRun` 纯本地文件检查，代码中没有任何模型调用入口；测试注入计数执行器断言声明、本地重新核验全过程 **0 次** 模型调用。此外 `TaskCoordinator.execute` 结束时若该 `runId` 存在验收记录会自动触发一次本地核验（同样 0 模型调用、NonCancellable 落库）。 |
| **新增 `files_glob`、`files_grep`、`files_read_range` 三个原生只读工具，限制工作区、分页和返回字节** | 全部 `ToolRisk.READ_ONLY`（ASK/PLAN/AUTO_EDIT 均只读自动放行，CHAT 聊天模式零工具暴露，PLAN 计划模式可用只读检索）。全部经 `WorkspaceFiles.resolve`/`readText`/`listFilesRecursive` 沙盒解析，拒绝 `..`、绝对路径逃逸与符号链接；`files_glob` 与 `files_grep` 在演示沙盒与 `customWorkspaceRoot` 下也经 `TaskCoordinator` 绑定到同一专属工作区（测试验证绝不回退默认工作区）。分页与字节硬上限：`files_glob` `limit` 1–100 + `offset` + `nextOffset`；`files_grep` 支持文字/正则/大小写/文件 glob 过滤，自动跳过二进制与超限文件（`skippedFiles` 计数），按 `limit` 与 `maxBytes`（默认 12 KiB、上限 32 KiB）分页且每次输出 UTF-8 字节数 ≤ `maxBytes`、`nextOffset` 严格前进不重复不遗漏；`files_read_range` 按行段流式读取（`startLine`/`endLine`/`limit`/`maxBytes`），单行超 4 KiB 截断保护、总输出 ≤ `maxBytes` 且超长单行也保证翻页前进，返回 `eof` 与 `nextStartLine`，测试用 512 B 紧字节上限翻完 300 行重组逐字等于原文。 |
| **用相同合成项目测量定位准确率和发送字节量** | 见第四节实测基准：同一 120 文件合成工程，`files_glob` 与 `files_grep` 定位准确率与召回率均为 **100%**，新工具组合发送字节量较逐个 `files_read` 全读减少 **98.67%**。 |

## 二、数据库迁移：Room v9 → v10（非破坏性）

- 新增两张表 `run_acceptance_specs`、`run_expected_artifacts`（索引分别为 `conversationId` 与 `runId`），`CREATE TABLE IF NOT EXISTS` 与 `CREATE INDEX IF NOT EXISTS`，不动任何旧表/旧列，无破坏性迁移。
- `MIGRATION_9_10` 已注册进 `AppDatabase.build`；新增 `LegacyDatabaseFixture.createV9` 与 `DatabaseMigrationTest.migratesV9ToV10KeepsRunBudgetAndAcceptanceTablesStartEmpty`：在 v9 库写入会话、消息、run、预算池与账本记录后再升级到 v10，断言 `user_version == 10`、旧数据完整保留、新验收表初始为空。全部历史迁移测试（v1/v2/v5/v6/v7/v8/v9 → v10）同步更新预期并全部通过（10 项）。
- **正式包真机模拟器原地迁移实测**：模拟器正式包原为 Room v9（26 会话、141 消息、39 条运行记录），`adb install -r` 安装 V8 包并冷启动后，Room 自动执行 v9→v10：三次读取数据库副本核对结果均为 **`user_version = 10`、26 会话、141 消息、39 条运行记录完整保留**，两张新表为空，只读走查后仍无任何多余种子。
- **降级提醒**：已升级到 Room v10 的设备（含本次模拟器）**不能直接 `adb install -r` 降级覆盖回 Room v9 或 v8 旧包**（`DALYOKO-v7.1-perf-room9.apk`、`DALYOKO-v7.1-fix-room9.apk` 等为 Room v9）。

## 三、TDD 红绿证据与老大命令验收

### 先红后绿证据
- 先写入完整 Room v10 迁移（迁移测试 10 项先验证通过）与三工具/`RunAcceptanceManager` 接口骨架（返回 `"{}"`/`"UNSET"` 占位，确保失败来自行为而非编译错误），编写 `V8BossAcceptanceInstrumentedTest.kt` 12 个行为用例。
- 首轮 12 个失败中 4 个因占位 JSON 被测试 `!!` 解引用抛 NPE，将测试取值换成 `AssertionError` 辅助断言后重跑干净红测：**12 个用例 12/12 以 AssertionError / ComparisonFailure 失败（`tests_started=12 failures=12`）**，原始日志归档于本机 `app/build/manual/overnight-2026-12-25/v8-2026-12-27/red-clean.log`（另有首轮 `red.log`）。
- 填入完整实现后定向验证：13 项 V8 核心/逻辑测试全过；补写 Compose 面板测试 `V8AcceptanceUiInstrumentedTest.kt`（修正 `ModalBottomSheet` 内生命周期流收集问题改为项目统一 `AlertDialog + collectAsState`、JUnit 方法 `: Unit` 返回类型后通过）。

### 老大指定三条命令（严格按序、离线、独立 Gradle 调用、前两项清旧结果目录防缓存）
1. `:app:testDebugUnitTest --offline` → **退出码 0**；JVM **213 项，0 失败、0 错误、2 项既有条件跳过**（36 个测试类；`ToolSpecSchemaTest` 等全部通过，3 个新工具 schema 合法）。
2. `:app:connectedDebugAndroidTest -PisolatedTest=true --offline` → **退出码 0**；隔离包全量 **170 项，0 失败、0 错误、0 跳过**（`156 + 12 V8 核心 + 1 V8 UI + 1 v9→v10 迁移 = 170`，XML 计数核实）。其中也覆盖了 V7.1 试做全部安全验收与 V6 的 1,195 节点合成档案切分回归。
3. `:app:lintDebug :app:assembleDebug --offline` → **退出码 0**；Lint **0 Error（40 Warning、1 Hint）**（与 V8 前基线完全相同，V8 新增代码 0 Warning）。

## 四、定位准确率与发送字节量实测（相同合成项目）

合成项目：12 个模块目录 × 每模块 10 个 `.kt` 文件 = **120 个 `.kt` 文件**（另有非 `.kt` 干扰文件），每文件 80 行填充文本；仅在 `d=2` 与 `d=7` 且 `f=3` 的两个文件中各埋入 5 行含特定标记 `HyphenatedCatalystZQX` 的代码行（共 **5 个已知精确行号 ground-truth 命中**，以及 120 个 `.kt` ground-truth 文件集合）。

| 指标 | 实测结果 |
|---|---|
| `files_glob` 分页收集文件集合定位准确率（Precision） | **1.0（100%）** |
| `files_glob` 文件集合召回率（Recall，120/120） | **1.0（100%）** |
| `files_grep` 内容定位准确率（5 个命中精确到 `(文件, 行号)`，无误报） | **1.0（100%）** |
| `files_grep` 内容定位召回率（5/5，无漏报） | **1.0（100%）** |
| 传统定位方式发送字节量（`files_list` + 逐个 `files_read` 全读 120 个文件） | **263,205 字节**（约 257.0 KiB） |
| V8 工具链发送字节量（`files_glob` 翻页全集 + `files_grep` 命中行 + `files_read_range` 3 行上下文窗口） | **3,494 字节**（约 3.41 KiB） |
| 发送字节量降幅 | **98.67%（约 75.3 倍缩减）** |

`files_read_range` 在 `maxBytes=512` 紧字节预算下实测单次返回最大字节数为 **454 字节**（严格 ≤ 512），且能完整翻页重组 300 行原文无丢行无重行。

## 五、交付物、装机与走查记录

- **正式 APK**：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v8.0-room10.apk`
  - 包名：`com.example.dalyoko`（`aapt` 核实）
  - 大小：**24,159,579 字节**（约 23.04 MiB）
  - SHA-256：**`3f2fbd737a47b897c9971450fb3fbdba466d44753e04fa45d31d3b442b44e195`**（模拟器内设备 `base.apk` SHA-256 与字节数完全一致）
- **覆盖安装方式**：`adb install -r`（不卸载、不清数据）。模拟器正式库已实测从 v9 原地升至 v10。模拟器上最终**仅保留正式包 `com.example.dalyoko`**（AGP 隔离包 `.validation` 已在走查后卸载）。
- **截图清单**（`app/build/manual/overnight-2026-12-25/v8-2026-12-27/screenshots/`）：
  1. `01-formal-menu-v8-entry.png`：正式包聊天菜单新增「成果验收与补缺（预期/部分完成）」入口（正式包只读走查，未写入任何预期种子）。
  2. `02-formal-v8-sheet.png`：正式包「成果验收与补缺」面板（尚无运行 ID 时的输入引导）。
  3. `03-v8-sheet-partial-1of2.png`：隔离包纯 UI 实测：输入两个预期文件（一个存在、一个缺失）点「确认预期成果」后，面板显示琥珀色大字 **`部分完成 · 1/2`**，顶部 `运行状态（独立保存）：COMPLETED`，已交付项显示绿色「已交付」+ sha256 版本与「打开证据/打开方式」链接，未交付项显示红色「未生成」与「文件不存在或为空」原因，下方「本地重新核验」「只补缺失项」按钮齐全。
  4. `04-v8-chat-banner-partial-1of2.png`：关闭面板后聊天页底部预算栏上方出现可点击横幅 **`成果验收：部分完成 · 1/2 · 未交付 1 项（点击查看原因与补缺）`**。
- **过程诚实说明（走查脚本失误已清理并复核）**：首次手写 uiautomator 脚本未校验前台包名且盲目按 Back 返回键，导致一条合成测试消息 `"hi"` 在隔离启动未落前台时误发进正式包（产生 1 个测试会话）。发现后已立即用正式包自身「删除对话」UI 删除该测试会话并核对正式库精确恢复 `26 会话 / 141 消息 / 39 运行 / 0 预期记录`（`user_version=10` 不变）。随后所有走查脚本加入**每次点击/输入前校验 `ResumedActivity` 包名等于目标包**的硬门禁（期间成功拦下两次活动返回栈落到正式包的隐患），正式包全程只读无新增数据。
- **未测与边界声明**：
  - **arm64 物理真机未由代理测试**（代理只操作 x86_64 模拟器 `Pixel_7_API_36`）；真机可用时建议用户在自有真机安装后自行走查「要两份只生成一份 → 部分完成 · 1/2 → 只补缺失项」与外部应用交付确认流程。
  - 外部应用「已打开编辑页」状态由面板「已打开外部编辑页」按钮（或 `markExternalPageOpened` 接口）显式记录，系统并不自动监听第三方 App 内是否真正保存文件——这正是老大要求的「只能显示待用户确认」，绝不由文件存在自动判交付。
  - 补缺沿用原预算池的剩余额度与次数上限；若原预算池剩余不足，补缺会按现有预算门禁规则触发预算不足暂停，不会自动追加预算或切换服务商。
  - 老大 `KIMI-DALYOKO-V5-V7.md` 第 6 节真实 DSH 接入 `SessionBackend` 与付费对照评测仍需 arm64 真机条件及用户单独明确授权，本次未做。
  - 回退步骤：未推送远端；若需回退代码用 `git revert` 本次本地提交；**数据库已升 Room v10 后不可直接覆盖装回 v9 包**（Room 不允许降级），需在新包上继续使用或清除数据后重装旧版（注意会清数据，正式个人数据不建议这样做）。
