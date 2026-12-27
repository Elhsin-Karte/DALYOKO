# DALYOKO 第三轮 Debug + 性能优化报告（2026-12-27，续两轮）

本轮接续「继续debug，优化性能」：仍用上一轮搭建的 `app/build/dev-tools/devkit.py` 快回路（一次增量构建安装 + `am instrument` 批量直跑多类），全程离线合成数据、Room 保持 **v9**（仅新增两个 `@Query` 只读查询方法与接口默认查询方法，零表结构/索引变更、无迁移）、零新增依赖与权限、未改 Manifest。本地提交不推送 GitHub。

## 一、新确认并修复的 2 个真实 Bug（5 个复现断言先红后绿）

### Bug 1：进程被杀留下半截工具批次后，当前分支永远无法再发新消息（P1 会话分支卡死）

文件：`app/src/main/java/com/example/dalyoko/harness/TurnPlan.kt`。

- 根因：一个模型回合可能同时发起多个工具调用（`assistant(toolCalls=[c1,c2])`）。`TaskCoordinator` 逐个执行并把每个工具结果行落库；若进程在第 1 个结果（`t1`）写入后、第 2 个结果（`t2`）写入前被系统杀死/强杀，`currentLeafId` 停在 `t1`（只有 `c1` 的响应，`c2` 缺失）。
  - 原 `planTurn` 调用 `require(isContextReadyForUserTurn(context))` 硬拦截：用户重新打开 App 在输入框发新消息直接抛 `该步骤没有完整回答。请重试原问题或选择其他分支。`，**无论发多少次新消息都被拦死**（只能靠手动切分支或重试旧问题绕过）。另外 `TurnPlan.toRequestMessages` 直接逐条 `toAgentMessage()`，绕过了 `MessageMappers.kt` 里 `toAgentMessages()` 的配对补齐逻辑；孤儿 `TOOL` 行或分支中部断配工具结果一旦出网，会被 OpenAI/DeepSeek/Anthropic API 以 400 拒绝。
- 修复（不写假消息进 DB、不破坏 `parentId` 链、不改纯函数 `isContextReadyForUserTurn` 语义以保持 `AgentLoopV3Test` 既有断言不变）：
  - 移除 `planTurn` 中那句硬抛错，允许新 `user` 消息直接挂在真实的 `context.last()`（数据库中真实存在的节点）之后；
  - 新增出网投影配对清洗器 `List<AgentMessage>.withStrictToolPairing()`，在 `TurnPlan.toRequestMessages` 返回前统一执行：在遇到下一个非 `TOOL` 消息前，自动为所有缺失响应的 `tool_call_id` 按序补齐 `TOOL` 错误结果（`ERROR: Tool execution cancelled before completion (interrupted run).`），并剔除孤儿/重复/无主的 `TOOL` 行、对 assistant `toolCalls` 去重 id；原有真实工具结果内容保持不变。该序列对 OpenAI `role=tool` 与 Anthropic 相邻 `user` 合并 `tool_result` 规则均合法。
- 测试：`planTurnAfterProcessKillMidToolBatchAllowsNewTurnAndPairsRequest`、`toRequestMessagesDropsOrphanToolResultsInsteadOfEmittingUnpairedToolRole`、`taskCoordinatorContinuesFromHalfPersistedToolBatchEndToEnd` 三项修复前全部 RED（报「该步骤没有完整回答…」），修复后全 GREEN，且断言新 `user` 的 `parentId` 指向真实已存在消息 id。

### Bug 2：崩溃/强杀遗留的 `RESERVED` 预算预留永久隐形占用预算，且界面无法核对（P1 预算账目死锁）

文件：`app/src/main/java/com/example/dalyoko/data/budget/BudgetGate.kt`、`BudgetStore.kt`、`data/local/BudgetDao.kt`、`AppContainer.kt`。

- 根因：`BudgetGate.withAttempt` 正常结束或捕获异常/取消时会结算（`SETTLED`）、转待核对（`PENDING_REVIEW`）或释放（`RELEASED`），但**进程被系统强杀 / OOM 杀死时这些收尾代码根本不会运行**，账本行永远停在 `RESERVED`：
  - 重启后没有任何逻辑清理它们，`sumOccupiedByDay` / `sumOccupiedByPool` 把它们的 `reservedCostMicros`（按 maxTokens 预估的预留额，往往远大于实际花费）**永久计入占用**，导致用户日预算或会话/试做任务预算被「幽灵预留」慢慢吃光、触发假 `DAILY_LIMIT` / `TASK_LIMIT`；
  - `RunLedgerSection` 界面只给 `PENDING_REVIEW` 显示「手动核对用量」按钮，尽管 `reconcileAttempt` 本身支持 `RESERVED`，用户面对永远卡在 `RESERVED` 的行**没有任何核对入口**。
- 修复：
  - `BudgetGate` 新增 `activePermits` 内存集合（严格在 `mutex` 锁内维护：`reservePermit` 返回后于同一锁内加入，在 `withAttempt` 的 `finally` 中于结算/释放/转待核对落库完成后才移除）；
  - 新增 `recoverStaleReservations()`：在 `mutex` 锁与数据库事务内找出 `RESERVED` 且 `attemptId !in activePermits` 的行（即上一进程遗留的死预留），调用既有 `markPendingLocked` 转为 **`PENDING_REVIEW`**——**保留预算占用直到用户核对，绝不擅自当免费释放**；转为 `PENDING_REVIEW` 后界面自动显示「待核对」红字与「手动核对用量」按钮（核对幂等，`reconcileAttempt` 对非 `PENDING_REVIEW/RESERVED` 返回 `false`）；
  - 接入 `AppContainer.recovered`（`TaskCoordinator.execute` 每次执行前先 `await` 它），保证在任何新模型请求发出前完成死预留清理，因此不会误碰本进程在飞请求；即便并发调用，`activePermits` 也保护在飞预留不被改成 `PENDING_REVIEW` 而阻断后续 `settleLocked`（`settleLocked` 只结算 `RESERVED`）。
- 测试：
  - `appContainerStartupRecoveryMovesStaleReservedToReconcilablePendingReview`：修复前 RED（重启后仍为 `RESERVED`），修复后断言转 `PENDING_REVIEW`、核对前占用额保持不变、核对后幂等结算。
  - `recoverStaleReservationsSkipsLiveInFlightPermitsAndDoesNotClobberSettlement`：真实并发跑一个在飞 `withAttempt`（阻塞在 latch 上）同时调 `recoverStaleReservations()`，断言只恢复死预留（返回 1）、在飞请求保持 `RESERVED`，释放后在飞请求正常结算为 `SETTLED`（不被卡成 `PENDING_REVIEW` 拒绝结算）。修复前桩返回 0 RED，修复后 GREEN。

## 二、本轮性能优化：`InputEstimator` 去大对象分配与序列化拷贝

文件：`app/src/main/java/com/example/dalyoko/data/budget/BudgetModels.kt` `InputEstimator`。

- 痛点 1：`textTokens(text)` 每次估算都要 `text.toByteArray(Charsets.UTF_8)` 为每一段消息/工具参数/描述**分配一份完整 UTF-8 字节数组**只为取 `.size`。长会话每次预算预览与每次出网前估算都反复制造几十~几百 KB 临时数组，加重 GC 抖动。
  - 优化：单遍 `Char` 扫描同时累加 UTF-8 字节数与 CJK 计数（ASCII 1 字节、2 字节段 2、合法代理对 4、BMP 3、孤立代理按 ART/JDK 替换字节 `?` 计 1 字节），零字节数组分配；`cjk` 范围与原 `codePointAt` 判断完全一致。
- 痛点 2：`contentBlockTokens` 处理图片块时用 `obj.toString()` 序列化整个 JSON（含完整 base64 字符串）再 `substringAfter("base64,")` 又复制一次大字符串。几张图就是几十 MB 的瞬时字符串拷贝。
  - 优化：直接从 `image_url.url` / `image_url` / `url` 字段的字符串值里用 `indexOf("base64,")` 和 `indexOf('"', start)` 定位首尾下标计算长度（字符串代数恒等式 `(if (endQuote >= 0) endQuote else s.length) - start` 与原 `substringAfter(...).substringBefore('"').length` 逐字符等价），找不到 `base64,` 时回退旧路径保持完全一致的估算值。
- **等价性与速度实测（设备 ART 上验证）**：
  - 5,000 组固定随机种子字符串（混入中文、CJK 标点、emoji、`𝄞` 代理对、孤立高/低代理、控制字符、欧元符号等）及图片块：`bodyTokens`、`toolSpecTokens`、`attachmentTokens`、`upperInputTokens` 与旧字节公式**逐项完全相等**（零数值漂移）。
  - 基准负载（40 段中文长文本 + 4 张 20 万字符 base64 图片块）：单次 `InputEstimator.estimate` 平均耗时 **46.66 ms → 6.46 ms（约 7.2 倍提速）**，并省去数 MB/次的临时堆分配。

## 三、验证记录（离线、串行、正式与隔离分开）

1. **开发期快回路（`devkit.py`）**：
   - 修复前：新测试 6 项中 **5 项行为断言 RED**（第 6 项为等价性+基准测试，修复前后均通过并提供前测 `46.66ms`）。
   - 修复后单批运行 6 个类 33 项（新 6 项 + 上一轮 `PerfOptimizationInstrumentedTest` + `BudgetLedgerRoomInstrumentedTest` + `TaskCoordinatorTest` + `AgentClosedLoopInstrumentedTest` + `DatabaseMigrationTest`）：构建 23.9s + 仪器测试 23.1s，**33/33 全部通过**（`DatabaseMigrationTest` 通过证明新增 `@Query` 方法未改变 Room v9 schema）。
2. **交付前干净全量**：
   - 正式一次离线调用 `:app:testDebugUnitTest :app:lintDebug :app:assembleDebug`（清旧 JVM 结果）：**JVM 213 项，0 失败、0 错误、2 跳过**；**Lint 0 Error（40 Warning、1 Hint）**。
   - 隔离包单独一次干净全量 `:app:connectedDebugAndroidTest -PisolatedTest=true`（无类过滤、清旧 `androidTest-results`）：**156 项，0 失败、0 错误、0 跳过**（`150 + 6 = 156`，XML 计数核实）。
   - 随后单独重跑非隔离 `:app:assembleDebug` 并 `aapt dump badging` 核实包名为 `com.example.dalyoko`。

## 四、正式包交付与装机核对

- 归档 APK：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v7.1-r3-room9.apk`
  - 大小：**24,061,275 字节**
  - SHA-256：**`6684bc239c9d5c9dc58a9395b0defda705d06ac846102a76fc6ca3dfd6c668c8`**（设备内 `base.apk` SHA-256 与字节数完全一致）
- 仅 `adb install -r` 覆盖安装；安装前、安装后、冷启动 App 6 秒后三次读取正式库副本核对（只读方式）：
  - 三次结果完全一致：`user_version = 9`、`conversations = 26`、`messages = 141`、`trial_groups = 0`、`trial_adoptions = 0`、`scheduled_tasks = 0`、`queued_sends = 0`；正式库原本 `RESERVED = 0`、`PENDING_REVIEW = 0`，冷启动恢复逻辑空跑无异常。模拟器上仅保留正式包 `com.example.dalyoko`。
- **边界声明**：测试均在 **x86_64 模拟器**（Pixel 7 API 36 / Android 16）完成，**arm64 物理真机未由代理测试**；全程离线未调用真实 API、未读密钥/聊天正文；未改 DSH/系统配置；电脑未关机；代码仅本地提交未 push。V8 仍未实施。
