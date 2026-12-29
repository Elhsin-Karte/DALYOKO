# 软件架构说明

本文面向第一次接触代码库的开发者，说明 DALYOKO 的模块划分、核心状态流与关键不变量。当前版本 8.6.2，数据库 Room v11，不依赖 LangChain 等现成 Agent 框架，Agent 工具循环为仓库自研 Kotlin 实现。

## 1. 分层结构

```text
ui/                        Compose 界面与对话框
  ├── chat/                ChatScreen、ContextEditorSheet、MemoryCenterDialog、Timeline、BranchExplorer
  ├── settings/            SettingsScreen、BackupRestoreDialog、UsageLedgerSection、DiagnosticReportDialog
  ├── importer/            ImportScreen、ImportViewModel（选择性导入与按会话动作 UI）
  ├── tasks/               TaskScreen、PersistentTasksCenterScreen
  └── trial/               分支试做工作室界面

harness/                   核心业务与 Agent 运行时（大部分纯 Kotlin，便于 JVM 单测）
  ├── TaskCoordinator      运行生命周期、事务提交、RUN_ENV 快照步、工具白名单与检查点工具范围交集
  ├── AgentEngine          多步模型↔工具循环、审批门控、插话 SteerInbox 消费、截断与 MAX_STEPS 处理
  ├── TurnPlan             不可变上下文投影（selected / selectedFiles / selectedAttachmentIds / toRequestMessages）
  ├── ChatQueueDrainer     应用级持久队列排空器（不依赖 ViewModel 存活）
  ├── SendSnapshotManager  发送快照 prepare → review → admit → execute、附件戳记 SHA-256 清单与预算预估
  ├── SendReviewPolicy     高风险发送复核判定（普通短文本直发，命中规则才复核）
  ├── ExecutionPolicy      统一三档权限模型与权限上限交集
  ├── ReadOnlyPreview      buildReadOnlyRequestProjection：只读完整请求预览（不执行真实上传）
  ├── ContextCompactor / ContextSegments / EditableContextEngine
  │                        上下文分片、分段摘要缓存、固定事实与来源条目构建
  ├── trial/               TrialManager（试做创建、执行、CAS 采用与撤销）、TrialOriginContext（来源前缀注入）
  ├── LongContextBenchmark / LongContextSemanticBenchmark
  │                        400 题 7 状态与 8 维 600 题多策略离线评测框架
  └── DiagnosticReportCollector / DiagnosticSanitizer / ErrorActionGuide
                           脱敏诊断报告与可操作错误指引

data/                      数据持久化、外部协议与文件引擎
  ├── local/               Room 实体、DAO、迁移（v1–v10 → v11）、HarnessRepository
  ├── DeepSeekApi.kt / AnthropicApi.kt / OpenAi...   HTTP/SSE 协议与 usage 解析（接 BudgetGate）
  ├── budget/              BudgetGate（预留/结算/待核对状态机、Mutex TOCTOU 防护）、PriceCatalog、InputEstimator
  ├── backup/              DalyokoBackupEngine、DalyokoBackupCrypto、ChatBackupExportService、BackupHealth、
  │                        WorkspaceBackupEngine、FullMigrationEngine
  └── importer/            DeepSeekExportImporter（导出 v3 ZIP 预览/导入/结构检查/附件安全落盘）
```

## 2. 核心数据不变量

1. **同会话消息树**：`messages.parentId` 只能指向同一 `conversationId` 内的消息；`conversations.currentLeafId` 是浏览/续聊指针，移动它绝不删除历史。试做的跨会话来源通过 `trial_groups`/`trial_branches` 表显式记录，并在组装 `TurnPlan` 时通过 `withTrialOriginContext` 在内存中前置来源共同前缀（不改写本地 `parentId`）。
2. **非破坏分支**：编辑历史提问、重试失败回复都从目标父节点新建子消息；重试通过最近失败 `agent_runs.userMessageId` 找到原用户提问而非猜测当前叶。
3. **预算与副作用顺序**：严格预算附件预检查在 `commit()` 与 `/files` 上传之前执行，且 `uploadDocument` 内部在发 HTTP 前再次预检查；被拦截时网络请求数为 0、草稿与暂存文件保留。预算账本预留与结算在 `Mutex` 临界区内完成，结果未知的请求保持占用或 `PENDING_REVIEW` 而不伪造 ¥0。
4. **队列不自动重复扣费**：
   - 队列项只有在消息 `commit` 落库成功后才释放为 `CONSUMED` 并推进下一条；
   - 提交前失败恢复原位置为 `PAUSED`；启动时发现的孤儿 `ADMITTED` 快照经核对已提交 run 或恢复为 `PAUSED`，绝不自动重发；
   - 插话残留与截断 `TRUNCATED` 不自动续跑；迁移恢复后的非终态快照统一 `PAUSED`。
5. **文件外部副作用 CAS**：试做采用、撤销与回滚在 `WorkspacePathLocks` 按规范化路径互斥锁内重新计算当前文件 SHA-256，与写前/写后预期哈希比对，第三方改动不覆盖，转入 `RESULT_REVIEW`。

## 3. 关键组件职责分离（降低大 ViewModel 耦合）

按「优先拆出最容易发生状态冲突、可独立测试的部分」原则，已独立成模块的组件包括：
- `ChatQueueDrainer`：接管应用级队列持久化与链式推进（之前依赖 ViewModel 存活与 Flow 去重触发）；
- `ChatViewModel` 中固定事实失效/编辑通过 `SettingsStore`（失效集合）+ `ContextPinDao`（文本）协作，模型与压缩只消费过滤后的有效 pin 列表；
- 三层备份分别由 `DalyokoBackupEngine`（聊天）、`WorkspaceBackupEngine`（工作区文件）、`FullMigrationEngine`（全量迁移）独立承担，互不破坏彼此格式与测试契约；
- `SendReviewPolicy`、`ErrorActionGuide`、`DiagnosticSanitizer`、`TrialOriginContext` 均为纯逻辑/独立类，便于 JVM 单测直接断言。

## 4. 测试分层与外部调用边界

- `app/src/test/`：纯 JVM 测试，可用 `MockWebServer`（`testImplementation` 专用，不在 androidTest 类路径上）。
- `app/src/androidTest/`：隔离包 `.validation` 仪器测试，只使用离线假 `ModelProvider` 或 `127.0.0.1` `ServerSocket` 回环 HTTP 服务器；所有正式网络目标与真实 API Key 均不接触。
