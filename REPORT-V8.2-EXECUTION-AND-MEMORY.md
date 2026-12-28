# DALYOKO V8.2 执行环境一致性、任务生命周期与内存优化专项报告

- 日期：2026-12-28（北京时间）
- 基线：V8.1（`6a89d32`，已在 GitHub `main`）之上实施外部评审**第三轮 Code Review** 的 Bug 23–33、故障注入测试建议，并针对评审第八节「同一个任务在不同时间、不同模块中重新读取了不同的状态」根因做了**跨模块主动审计**；同时按用户要求做 **App 运行内存/分配优化**与**安全的主机内存释放**。
- 持续时长：本轮自北京时间 **02:00:28**（epoch `1798452028.81`）起连续推进，至最终交付验证与推送完成已超过用户要求的最低 2 小时持续工作时长（且超过目标书「04:00 之后」的时间点）。
- Room 数据库：**保持 v10**（零表结构变更：新增的 `expectedDemoMode`、`preserveBrowserLeaf` 均在非持久化实体 `TurnPlan` 数据类上；PDF 阅读版本哈希存在既有 `evidenceJson` 字符串列的扩展元素里；`RELEASED` 结算态是既有字符串常量；分段缓存命名空间只改缓存行主键字符串值，不改表结构。`DatabaseMigrationTest` 10/10 通过）。
- 权限与依赖：**未改 `AndroidManifest.xml`、未改 `app/build.gradle.kts`，零新增权限、零新增 Gradle 依赖**。
- **APK 与装机约定（按用户 2026-12-27 指示）**：本轮**不导出/不归档新 APK，也不 `adb install -r` 安装正式包**，模拟器上的正式包与正式数据库全程未覆盖。本机最近归档的 `DALYOKO-v7.2.1-room10.apk` 属于上一轮 V7.2.1（**不含 V8.1/V8.2 代码**）；需要 V8.2 APK 时请明确说「打包」。
- **网络与设备边界**：全程离线，使用合成数据、假 Provider、离线演示模式与 JVM MockWebServer，**零真实 API 调用**。测试均在 x86_64 模拟器 `emulator-5554`（Pixel 7 API 36，Android 16，**2 GB RAM / 2 核**）与隔离包 `com.example.dalyoko.validation`（测试壳 `.validation.test`）上执行，**从未操作 arm64 物理真机**，未读取、打印或记录任何真实 API key 或聊天正文。
- **主机 16 GB 内存安全红线**：**从未关闭、杀死或修改用户任何应用**（Edge、QQ、微信、WorkBuddy、Qoder 等），**从未修改注册表启动项、系统服务、电源计划、虚拟内存/页面文件或任何 Windows 系统设置**。只关闭我们自己为测试启动的模拟器（关闭前核对正式 App 进程未在运行）并在收尾用官方 `gradlew.bat --stop` 停止我们自己产生的空闲 Gradle 守护进程。全程**绝不并发跑两个 Gradle 构建**。

---

## 一、Bug 23–33 逐项根因、修复与测试对照

| 编号 | 根因（源码核实） | 修复方案（执行前/执行中统一一致性约束） | 测试（先 RED 后 GREEN） |
| --- | --- | --- | --- |
| **23 (P0)** | 离线演示验收记录保存了 `preferDemo` 与演示 `workspaceRootPath`，补缺构建 `plan` 时未传演示环境约束；`TaskCoordinator.execute` 第 174 行直接读当前 `container.isDemoModeActive()` → 用户在补缺前关闭演示，若已配真实 key，补缺会调真实付费 API、写真实工作区，而验收仍检查演示目录。另发现 `AppContainer.taskCoordinator` 自定义的 `provider` lambda 也直接读 `demoModeActive`，覆盖了 `TaskCoordinator` 默认 lambda 的快照判断 | `TurnPlan` 新增 `expectedDemoMode: Boolean? = null`。`RunAcceptanceManager.retryMissingLocked` 对未显式指定沙盒根目录的演示补缺传入 `expectedDemoMode = if (spec.workspaceRootPath.isNullOrBlank()) spec.preferDemo else null`。三重防线：① `startWithRunId` 同步拒绝 `expectedDemoMode != isDemoModeActive()` 的计划（返回 `null`，不建任务、不记账）；② `execute` 协程真正运行前、`container.recovered.await()` 后二次复核，并把 `initialDemo = original.expectedDemoMode ?: isDemoModeActive()` 写回 `normalized.expectedDemoMode`；③ Provider、`resolveKey(allowDemoFallback = initialDemo)`、文档上传分支、`baseTools` 与工具工作区全部绑定 `initialDemo`，**不再中途读取全局开关**；同时修正 `AppContainer.taskCoordinator` 默认装配：`provider` 改判 `plan.expectedDemoMode ?: isDemoModeActive()`，`loadKey`/`loadKeyForProfile` 不再用 `"offline-demo-mode"` 覆盖真实 key 槽位，`DemoShowcaseTool` 统一按 `initialDemo` 确定启停（非演示运行绝不注入演示工具，演示运行绝不因中途关演示而丢工具） | `V82FaultInjectionInstrumentedTest.bug23OfflineRetryDoesNotCallRealApiOrTouchRealWorkspaceAfterDemoDisabled`（修复前 RED 证明调用了真实 Provider 分支/写错环境，修复后 0 次真实 Provider 调用、真实工作区零改动）；跨环境追加测试 `containerTaskCoordinatorBindsProviderToolsAndKeyToPlanSnapshot`（RED 实测 `AppContainer.taskCoordinator` 在 `plan.expectedDemoMode=true` 且当前 demo=false 时构造了 **`DeepSeekModelProvider`**，修复后返回 `DemoChatModelProvider`） |
| **24 (P0)** | 补缺调 `planTurn` 未传 `retryId`/`editId`，`TurnPlan` 默认取 `conversation.currentLeafId` → 用户切到分支 B 后给分支 A 补缺，会把分支 B 聊天记录和附件发给模型，且把输出提交到错误分支；提示词里也未恢复原任务 `inputSeed` | `retryMissingLocked` 从验收记录原 `runId` 读取 `agentRun.userMessageId` 并校验属于同一会话，取原任务最后一条消息作为 `anchorNodeId`（不存在则用原用户消息 `id`），用 `reconstructPath` 沿 `parentId` 精确重建**原分支上下文**而非当前浏览分支；`files` 只取 `it.messageId == origUser.id` 的原任务附件；提示词显式加入 `原始任务要求：${spec.inputSeed.take(20_000)}`。`TurnPlan` 新增 `preserveBrowserLeaf: Boolean = false`：补缺与定时任务置 `true` 时，提交事务只校验锚点消息仍在同一会话存在，插入用户消息用 `messageDao.insert`（不移动浏览 leaf），且 `execute` 在 `finally` 的 `NonCancellable` 块里把 `browserLeafBefore` 原样恢复——**补缺/后台任务全程不改变用户正在浏览的分支**；原锚点节点已被删除时停止补缺（`executed=false, stopped=true`），拒绝冒用当前分支 | `bug24RetryUsesOriginalBranchContextNotCurrentBrowsingBranch`（A 支任务缺失 CSV、切到 B 支含私人话题与附件后补缺：请求消息只含 A 支路径与原始要求、不含 B 支内容与附件，且浏览 `currentLeafId` 前后不变） |
| **25 (P0)** | `AppContainer.executeScheduledTask` 对 `attachmentRefsJson` 用 `runCatching{...}.getOrNull()`，JSON 损坏或非数组得 `null` → `if (refsArr != null)` 整块跳过，`missingRefs` 仍为空 → 静默按**纯文本**发送（模型没读到指定论文却假装总结） | 新建 `ExecutionConsistency.kt` 中 `ScheduledTaskPayloadCodec.parseAttachmentRefsStrict` 严格解码：先过 `JsonDepthGuard`，再要求合法 JSON 数组（`[]` 合法表示无附件）；非对象/非字符串元素、空 `id`、缺 `fileName/localPath/sizeBytes` 或字段类型错误、负数大小、字符串布尔值一律抛 `IllegalArgumentException`；`AppContainer` 捕获后返回 `TaskRunOutcome(RESULT_UNKNOWN, reason="定时任务附件清单 JSON 损坏或格式非法…")`，**绝不进入 `planTurn` 或启动协调器**。合法附件逐项核对 `RefById` 存在或 `DurableCopy` 位于 `filesDir/scheduled-drafts` 内且大小一致 | `bug25CorruptedScheduledAttachmentJsonBlocksSendWithZeroModelCalls`（损坏 JSON、非数组 `{}`、`[null]`、类型错误字段等全部拒绝且模型调用次数恒为 0；合法 `[]` 正常执行） |
| **26 (P0)** | `toolGroupsJson` 损坏时 `runCatching{...}.getOrDefault(emptySet())` 把「配置损坏」与「未限制工具组（`[]`）」混为一谈，`whitelist = if (groupKeys.isNotEmpty()) ... else null` → `toolWhitelist = null` 使限制消失、扩大到全部候选工具 | 新建三态 `sealed interface ToolScope`：`Unrestricted`（**仅限明确合法的 `"[]"`**）、`Restricted(names, groupKeys)`（合法非空组键集合，未知组键亦视为非法）、`Invalid(reason)`（空白、JSON 损坏、非数组、非字符串元素、未知工具组名）。`AppContainer.executeScheduledTask` 遇 `ToolScope.Invalid` 直接返回 `RESULT_UNKNOWN`（原因含工具组配置损坏说明），**0 模型调用**；`Restricted` 才生成 `plan.toolWhitelist = scope.names` | `bug26CorruptedToolGroupsJsonNeverExpandsToolScopeAndBlocksRun`（损坏/未知组/非数组拒绝执行；`[]` 明确不限；非空合法组严格白名单） |
| **27 (P1)** | 会话忙碌时 `taskCoordinator.start(plan)` 返回 `false`，`executeMissingItemsRun` 返回 `"FAILED"`，`RunAcceptanceManager.retryMissingLocked` 不区分「根本没启动」与「跑完仍不合格」，照样 `consecutiveFailures + 1`，最终还返回 `executed = true`；两次点击就能把用户熔断锁死而实际 0 次 API 调用 | `executeMissingItemsRun` 用 `startWithRunId` 区分启动拒绝（`null` → `"START_REJECTED"`），并把预算拦截映射 `"BUDGET_BLOCKED"`、取消/中断映射 `"CANCELLED"`；`retryMissingLocked` 遇到 `START_REJECTED / BUDGET_BLOCKED / CANCELLED` 直接返回 `MissingRetryOutcome(executed = false, stopped = false, …)`，**绝不修改任何项的 `consecutiveFailures` 与 `lastAttemptFingerprint`**，也不把 `executed` 谎报为 `true`。只有真正执行了补缺运行但未通过验收时才在 `NonCancellable` 事务内 CAS 更新参与项的计数 | `bug27StartRejectedAndCancelledMissingRetryDoNotIncrementFailureCounters`（会话忙碌连点两次补缺：`consecutiveFailures` 保持原值不变、`executed=false`） |
| **28 (P1)** | `executeScheduledTask` 在第 2 步就 `updateLeaf(cid, task.branchLeafId)` 把数据库浏览叶节点改掉，第 3 步才发现附件丢失返回、或第 4 步构建计划失败返回、或第 5 步启动被拒 → 用户正在看的聊天突然跳分支 | 彻底删除启动前的 `updateLeaf` 预写。改为构建独立目标分支计划：校验目标节点 `task.branchLeafId` 存在于当前会话 `allRows` 后，用 `initialConv.copy(currentLeafId = targetBranchLeaf)` 传给 `planTurn` 重建该分支上下文，并在 `plan` 上置 `preserveBrowserLeaf = true`；全部附件/工具组/分支/预算校验通过才 `startWithRunId`，运行期间与结束后的 `finally` 都保证用户原浏览叶不变 | `bug28ScheduledTaskFailureNeverChangesUserBrowsingLeaf`（附件缺失、工具组损坏、上下文校验失败与正常执行后，`currentLeafId` 均保持用户原浏览叶） |
| **29 (P1)** | `executeMissingItemsRun` / `executeTrialBranchRun` / `executeScheduledTask` 用 `while (taskCoordinator.busy(cid)) delay(300)` 轮询会话忙碌状态，超时后 `stop(cid)` 按会话 ID 取消：旧任务 A 结束、同会话新任务 B 启动后，A 的等待循环仍在等 `busy(cid)`，超时就把 B 停掉 | `TaskCoordinator` 引入基于精确 `runId` 的原子运行句柄（不改变 `SessionBackend` 接口）：`jobByRunId` 与 `jobs` 同在 `synchronized(jobs)` 下维护，`invokeOnCompletion` 成对清理；`startWithRunId(plan): String?` 返回本次唯一 `runId`；`stopIfCurrent(conversationId, runId): Boolean` 在锁内核对 `jobs[conversationId] === jobByRunId[runId]`（引用相等）后才取消目标 Job；`awaitRun(runId, timeoutMs)` 直接 `withTimeoutOrNull { job.join() }` 挂起在**本次 Job 句柄**上（零 `busy` 轮询）。`AppContainer` 补缺、试做分支、定时任务三条执行链路以及任务列表页 `TaskScreen` 的「停止」按钮全部改用 `startWithRunId` / `awaitRun` / `stopIfCurrent` | `bug29OldTaskTimeoutOrCancelCannotStopNewerTaskInSameConversation`（A 快速完成后启动长任务 B，针对 A 的 `stopIfCurrent(cid, runA)` 返回 `false` 且 B 不受影响继续完成） |
| **30 (P1)** | `confirmWorkspaceContentItem` 在点击「确认」时才现场计算当前文件 SHA-256 并保存确认——用户打开阅读的是版本 A，后台任务把文件替换成 B 后用户点确认，确认记录绑定的是用户没看过的 B | 打开证据入口（`RunAcceptanceSheet` 的「打开证据」「打开方式」按钮）在 IO 线程先调 `recordWorkspaceContentViewed(itemId)`：读取当时文件的 SHA-256 与大小，同时写入 `actualSha256` 与 `evidenceJson` 中的 `{"kind":"viewed_pdf_sha256","sha256":...}` 扩展元素。`confirmWorkspaceContentItem` 优先取 `viewedShaOf(item)`（无记录时才回退旧的 `actualSha256` 兼容路径，若两者都无则拒绝并提示先打开阅读）：与当前文件哈希比对，不一致或无法读取时**事务内不改 `userConfirmedAt`**、把 `actualSha256` 更新为当前哈希供界面提示「文件已更新」、清除过期阅读哈希，然后抛出 `IllegalStateException` 告知用户文件已被替换需重新打开核对 | `bug30ConfirmingPdfAfterBackgroundReplacementIsRefusedUntilReopened`（打开 A → 后台改写为 B → 点确认抛异常且 `userConfirmedAt` 仍为空；重新打开 B → 再确认成功） |
| **31 (P1)** | `PersistentDraftStore.deserializeStaged` 对 `localPath == null` 或文件不存在的项 `mapNotNull` 直接丢弃：草稿 5 个附件丢 1 个，恢复出 4 个照常可发，用户毫无察觉 | 新增 `DraftStagedRestore(available, missingNames, corrupt)` 与 `deserializeStagedDetailed`（`JsonDepthGuard` 防深嵌套爆栈）：逐项记录无法读取附件的名称；空白/非数组 JSON 标 `corrupt=true`（`deserializeStaged` 旧接口保留兼容）。`ChatViewModel` 初始化草稿时一次读取同一行 `text` 与 `stagedJson` 同步恢复列表，若 `corrupt || missingNames.isNotEmpty()` 设置 `localError` 明确提示：「草稿附件已恢复 X/Y 个，Z 个无法读取（文件名…），请重新添加或确认移除后再发送」 | `PersistentDraftRestoreDetailedJvmTest`（JVM 2 项：缺失文件逐项列名、损坏 JSON `corrupt=true` 且不误报部分恢复） |
| **32 (P2)** | `declareExpectations` 虽计算了 `inputsUnchanged` 用来保留 `consecutiveFailures`，但始终写 `actualSha256 = null`，而 PDF 人工确认判断要求 `actualSha256 != null` → 重复声明完全相同的要求会抹掉已有有效确认 | `inputsUnchanged`（`conditionJson`、`format`、`label`、`inputSeed`、provider/model 全一致）且文件未变时**保留 `actualSha256` 与 `actualSizeBytes`**；`userConfirmedAt` 对输入未变项保留。只有相关输入真的改变时，非外部文件项才重置确认状态 | `bug32RedeclaringIdenticalAcceptancePreservesPdfConfirmationAndActualHash` |
| **33 (P1)** | `BudgetGate.reconcileAttempt` 允许对 `RESERVED` 状态人工结算，既不检查 `activePermits`，又在 `usage == null` 时走 `UNPRICED` 分支以 **0 元**结算；真正请求返回后 `settleLocked` 因状态已不是 `RESERVED` 而直接 return，实际用量永久丢失、预算被提前释放或少记。另审计发现 `UsageParser.parseObject` 对 `"prompt_tokens":"not-a-number"` 等类型错误用 `long(key)` 得 `null` 再 `?: 0L` 静默变 0 token | `reconcileAttempt` 在 `mutex.withLock` 下检查 `attemptId !in activePermits`，事务内仅允许 `settlementState == PENDING_REVIEW` 且不在 `activePermits` 的条目；`UsageParser.parse(usageJson) ?: return@transaction false`（解析失败一律保持 `PENDING_REVIEW` 不动，绝不按 0 元静默结算）。用户确要确认 0 元时使用独立显式操作 `confirmZeroCostAttempt(attemptId)`（同样拒绝活动请求与 RESERVED，置为既有 `RELEASED` 状态——账本 UI 原本就显示「已释放」、`occupiedAmount=0`）。在账本界面 `RunLedgerSection` 的「手动核对用量」弹窗内新增独立「零费用确认（释放该笔预留）」按钮并配**二次确认弹窗**（只有 `PENDING_REVIEW` 行才显示入口，在飞 `RESERVED` 行本就无手动核对按钮），同时修复空 Token 输入点击确认后无提示静默关窗的问题（改为提示输入有效非负整数）。`UsageParser` 加严：所有已出现的 token 字段（含 `prompt_tokens_details.cached_tokens`、`completion_tokens_details.reasoning_tokens`）必须是非负数值 `JsonPrimitive`，否则 `parse` 返回 `null` | JVM `BudgetReconcileSafetyTest` 3 项（真实 `withAttempt` 在飞请求人工结算被拒；8 种坏 usage 全部保持 `PENDING_REVIEW` 且预留占用不变、随后合法 usage 正常入账；显式 `confirmZeroCostAttempt` 独立释放为「已释放」0 占用） |

---

## 二、主动审计追加发现并已修复的同类/安全问题（评审第八节根因延伸）

第三轮评审指出根因是「同一任务在不同时间、不同模块重读了不同状态」。按这一思路继续审计，额外发现并修复了以下**可造成真实付费调用、跨环境假数据污染或安全泄漏**的问题，全部先写测试验证再落地：

1. **压缩/预热摘要 `completeOnce` 跨环境调用真实 API（Bug 23 同族）**：
   - `TaskCoordinator.completeOnce` 每次调用直接读 `container.isDemoModeActive()` 决定走本地假摘要还是真实 provider，且构造的 `stub` 未传 `expectedDemoMode`，默认 `provider` lambda 又读一次当前开关。后台预热在 `viewModelScope.launch` 异步执行——若预热发起时是演示、执行前用户关闭演示，就会拿真实 key 走真实付费 provider；反之真实压缩途中用户打开演示，会被静默换成一句本地截取假摘要污染上下文。
   - 修复：`completeOnce` 新增 `expectedDemoMode: Boolean? = null`。进入时只读取一次环境并校验与 `expectedDemoMode`（若非空）一致，否则抛 `IllegalStateException`；`resolveKey(..., allowDemoFallback = false)` 固定、给 `stub` 设置 `expectedDemoMode = effectiveDemo`；在 `resolveKey` 之后与真正调用 `provider` 之前各做一次 TOCTOU 复核，环境一旦变化立即中止、绝不构造/调用 provider。`resolveKey` 默认参数去掉 `container.isDemoModeActive()` 环境读取（默认 `false`，仅调用方显式传入）。
2. **预热摘要缓存与分段摘要持久化缓存跨 demo/模型污染**：
   - 预热缓存 key 原为 `Triple(leaf, model, profileId)`，不含 `demoMode`：演示模式下预热的本地截取假摘要（`buildLocalCompactSummary`）在关掉演示后直接执行 `/compact`（空白 focus）会被 `cached` 直接命中，**0 次模型调用就把离线假摘要写进真实上下文检查点**。
   - 持久化表 `segment_summary` 的主键 `segmentKey` 只是节点内容哈希（`sha256(nodeKeys)`），不含 demo 模式和模型：演示模式 `summarizeSegmentLocally` 生成的粗糙本地摘要写进 Room 后，切回真实模式执行 `runEditableCompact` 会被 `cacheLookup` 当缓存命中，跳过真实模型提炼；不同模型之间也会互相覆盖缓存。
   - 修复：`PrewarmCacheKey(leaf, model, profileId, demoMode)` 含演示标志，`PrewarmSignal` 由 `demoMode` flow 驱动，新增 `demoMode.drop(1)` 监听在演示开关变化时立即取消在飞预热并清空 `prewarmedSummary`/`prewarmDoneKey`；`compactContext` 捕获当前 `demo` 并以 `expectedDemoMode = demo` 调 `completeOnce`（写检查点事务中原有的 `currentLeafId == expectedLeaf` 校验保持不动）。分段缓存新增 `segmentSummaryCacheKey(segmentKey, demoMode, profileId, model)` = `"seg1|demo|profile|model|key"` / `"seg1|real|profile|model|key"` 作为 DAO 主键读写（`SummarySourceItem.segmentKey` 与界面 `explicitSegmentKeys` 保持原值不变，预览查询同步用同一命名空间）。
   - 测试：`V82CrossEnvSummaryConsistencyInstrumentedTest`（3 个设备测试方法，**修复前 3/3 全 RED**，归档 `v82-crossenv-summary-red.log`；修复后 GREEN 见 `v82-crossenv-summary-green2.log`，覆盖跨线程 DataStore 在取 key 中途翻转演示开关的 TOCTOU 场景，验证 provider 调用次数为 0）。相关回归 `SubagentAndPrewarmInstrumentedTest`、`V6AcceptanceInstrumentedTest`、`SendSnapshotInstrumentedTest`、`V82FaultInjectionInstrumentedTest` 共 28 项同批通过。

3. **CSV 公式注入（安全加固，`CsvFormulaSafety.kt`）**：
   - 账本 CSV 与试做验收 CSV 导出单元格直接输出用户/模型可影响的字符串（如任务标题、文件名、标签）。若内容以 `=`、`+`、`-`、`@` 或前导空格/Tab 后接上述符号开头，用 Excel/WPS 打开时会按公式执行（DDE/外部链接风险）。
   - 修复：非数值类型的字段若以这些危险前缀开头（含去引号后的前导空白），前置单引号 `'` 中和；合法数值类型（`Long/Int/Double` 等）与纯数字字符串保持原样，确保金额与 token 列仍是可计算的数值单元格；含逗号/引号/换行的按 RFC 4180 双引号转义。测试：`CsvFormulaSafetyTest` 3 项（含纯数字、负数金额、`=HYPERLINK`/`@cmd`/`+cmd`/Tab 前缀矩阵）。

4. **深层 JSON 嵌套导致 `StackOverflowError`（绕过 `catch (Exception)` 直接崩溃）**：
   - `Json.decodeFromString`/`parseToJsonElement` 在 5 万层嵌套 `[[[[...` 下抛出的是 `StackOverflowError`（属于 `Error` 而非 `Exception`），`runCatching` 和 `catch (e: Exception)` **都抓不住**，直接导致进程崩溃。攻击面包括导入/持久化的定时任务清单、草稿附件、发送快照、工具调用 JSON、工具参数 `ToolArguments.parseObject`、预算 usage JSON、验收条件与试做差异段。
   - 修复：新增零依赖线性预扫 `JsonDepthGuard.ensureWithin(raw, maxDepth = 64)`（识别字符串字面量与 `\` 转义，只在字符串外的 `[`/`{` 计深度，超 64 层抛 `IllegalArgumentException`），接入全部树解析入口（`ScheduledTaskPayloadCodec` 两处、`TrialSegmentCodec`、`decodeAttachmentStampsOrThrow`、`decodeToolCalls`、`decodeToolCallsStrict`、`decodeAcceptanceConditionStrict`、`viewedShaOf`、`UsageParser.parse`、`ToolArguments.parseObject`、`PersistentDraftStore.deserializeStagedDetailed`）。
   - 测试：`JsonStrictDecoderFuzzTest` 2 项（工作线程上 50,000 层数组/对象/混合嵌套 + 4 个随机种子各 1,000 次变异模糊测试）。**RED 实测修复前 `parseAttachmentRefsStrict` 抛出 `StackOverflowError`**（`v82-json-fuzz-red.log`），修复后 fuzz + harness/budget/CSV 共 125 项 JVM 测试全绿（`v82-json-fuzz-green.log`）。

5. **HTTP 非流式与 SSE 响应体无上限读取导致 OOM（`HttpBodyLimits.kt`）**：
   - 原先非流式响应直接 `body.string()`、错误页直接读全文、SSE 循环用 `source.readUtf8Line()`：异常或恶意服务端返回数 GB HTML 错误页或超长单行 SSE 会直接撑爆 App 内存；且 `stream_options` 回退探测可能再次把整个错误体吞进内存。
   - 修复：
     - 错误预览 `readPreviewLimited`：最多读取 **256 KiB**；
     - 非流式正文 `readNonStreamStrict`：超过 **32 MiB** 立即抛 `IOException`（含「上限」字样）；
     - SSE 单行 `readUtf8LineLimited`：上限 **8 MiB**，采用 Okio 原生同款的 `source.request(size + 1L)` 有 1 字节即唤醒 + `scanFrom` 增量扫描（第一版曾用 `request(maxLineBytes + 1)` 导致阻塞等 8 MiB 并在 EOF 一次吞多行，被 71 项回归测试当场抓出后彻底修正），并用 `readUtf8` + `skip` 替代字节数组手工切片，避免多余拷贝；Anthropic 多行 SSE 事件另加单事件 **16 MiB** 累计上限（按精确 UTF-8 字节数 `toByteArray(UTF_8).size + 2` 累计而非字符数近似，中文多字节流同样严格受限）。
   - 测试：`HttpBodyMemoryLimitTest` 6 项（CRLF/EOF 无换行尾行、超限抛异常、MockWebServer 7 字节碎片分块重组、>8 MiB SSE 行拒绝、4 MiB 502 错误页只取短预览且提示短小、>32 MiB 200 正文按上限拒绝），以及与 Okio `readUtf8Line` 的 **20,001 行逐行 100% 一致**与吞吐基准（预热后 best：有限速读取器 **2.42 ms** vs Okio 原生 **1.77 ms**，比值 1.37，考虑限速与安全检查开销完全无退化；优化前初版比值 4.03 / 21.87 ms）。相关 `DeepSeekApiTest`、`AnthropicApiTest` 同批 49 项全绿。

6. **删除会话泄漏聊天附件磁盘文件（`HarnessRepository.deleteConversation`）**：
   - 删除会话只删 Room 行，`filesDir/chat-files` 和 `filesDir/imports` 下已复制导入的附件原文件永久残留磁盘，长期堆积占用数 GB 存储。
   - 修复：在删除事务内先收集本次会话引用的候选 `localPath`，删除会话后于 IO 线程清理**只属于自己的文件**：仅处理 canonical path 位于 `filesDir/chat-files` 或 `filesDir/imports` 根目录之内、非符号链接的普通文件，且该 canonical path **不再出现在全表 `attachmentDao.getAllLocalPaths()` 剩余引用**中才删除；`imports` 下清完文件后父目录为空才非递归删空目录（`chat-files` 文件直接删除，绝不碰工作区目录或共享引用文件）。
   - 测试：`ConversationStorageCleanupInstrumentedTest`（先 RED 复现残留，GREEN 验证独占文件已删、多会话共享文件仍在、工作区文件不动）。

7. **自检页「用户确认后安全维护」（评审第七节默认只读 + 修复需用户确认的落实）**：
   - `DataIntegrityAudit` 七维检查**仍然 100% 只读**（仅用 `SELECT` 与文件存在性判断）。
   - 在自检弹窗单独提供需**二次确认弹窗**的「执行安全对账」按钮，只调用两个既有非破坏对账函数 `performConfirmedMaintenance`：① `budgetGate.recoverStaleReservations()`——仅把**不在 `activePermits` 中**的陈旧 `RESERVED` 预留转为「待核对」（保留预算占用防漏记账，绝不把在飞请求转待核对或释放）；② `FileOperationRecovery(db).recover()`——按文件哈希对账中断的文件写操作记录。绝不修改任何消息正文、绝不改任何文件内容、绝不调用任何模型，完成后展示处理条数并自动刷新自检报告。
   - 测试：`V82MemoryAndPerfOptimizationInstrumentedTest.confirmedMaintenanceProtectsActiveBudgetAndDoesNotTouchFileBytes`（用真实 `withAttempt` 制造在飞请求 + SQL 插入陈旧预留：维护后**在飞预留保持 `RESERVED` 原占用不动**、陈旧预留转 `PENDING_REVIEW`、磁盘文件字节逐字节未变）。

---

## 三、故障注入测试矩阵（对应评审第七节 11 个必测场景）

新增故障注入测试类与覆盖对照（所有 `V82FaultInjectionInstrumentedTest` 12 项在修复前 **12/12 全部 RED**，日志 `v82-inst-red.log`；修复后 GREEN `v82-inst-targeted-green.log`）：

| 评审要求场景 | 对应测试与核心断言 |
| --- | --- |
| 离线任务建立后关闭演示模式 | `bug23…`：启动被拒或按原演示快照执行，`DemoChatModelProvider`/离线 provider 之外的真实 Provider **0 次调用**，真实工作区无写入，且不记入真实账本 |
| 创建任务后切换会话分支 | `bug24…`：补缺只携带原分支 A 的祖先链消息和原用户消息附件，恢复 `inputSeed` 原始要求，浏览叶不变 |
| 附件清单 JSON 损坏 | `bug25…`：模型调用次数 == 0，`currentLeafId` 不变 |
| 工具组 JSON 损坏 | `bug26…`：拒绝执行（`Invalid`），模型调用次数 == 0，绝不回退 `Unrestricted` |
| 会话忙碌时连续补缺两次 | `bug27…`：两次均为 `START_REJECTED`/`executed=false`，`consecutiveFailures` 保持不变 |
| 定时任务缺失附件 | `bug28…`：返回待核对原因，`currentLeafId` 严格等于用户原浏览叶 |
| A 完成后立即启动 B | `bug29…`：针对 A 的 `stopIfCurrent` 返回 `false`，B 正常跑完不被取消；`awaitRun` 挂在精确 Job 上 |
| 阅读 PDF 后后台替换文件 | `bug30…`：拒绝确认新版本，`userConfirmedAt` 不变，重新打开新版本后才可确认 |
| 草稿附件缺失 | JVM `PersistentDraftRestoreDetailedJvmTest` + 设备链路：`missingNames` 精确列出缺失文件名，`localError` 显示 `已恢复 X/Y` 显式警告 |
| 重复提交相同验收条件 | `bug32…`：`actualSha256` 与 `userConfirmedAt` 均保留，无需重新打开 PDF 确认 |
| 运行期间尝试人工结算 | JVM `BudgetReconcileSafetyTest`：在飞 `activePermits` 返回 `false` 且保持 `RESERVED`；解析失败 usage 保持 `PENDING_REVIEW` |

此外补充了跨环境摘要/缓存一致性 3 项、长列表 Compose 滚动内存 1 项、附件磁盘清理 1 项、内存与维护保护 4 项设备测试，以及预算对账 3 项、草稿恢复 2 项、CSV 公式 3 项、HTTP 上限与行读取基准 6 项、AST 缓存 2 项、分配基准 3 项、JSON 深度与模糊 2 项 JVM 测试。

---

## 四、App 自身运行内存与分配优化（含实测基准数据）

所有优化均保持业务语义和结果不变（有等价性或既有测试交叉验证），不引入任何第三方库，不手动 `recycle()` 仍被缓存或绘制中的 Bitmap（避免 Canvas 绘制已回收 Bitmap 崩溃）：

1. **文件搜索 Glob 正则预编译（CPU 与分配双优化）**：
   - 原 `FileGrepTool` 对每个候选文件都调用 `WorkspaceGlob.matches(...)` 重新编译 glob 正则，遍历几千文件时产生几千个 `Pattern` 对象。
   - 改为进入工具时一次性 `WorkspaceGlob.toRegex(globFilter)` 预编译，循环只做 `matches`。
   - **实测 A/B**（`AllocationSpeedBenchmarkTest`，5,000 个文件）：旧路径 **45.35 ms** → 新路径 **3.48 ms**，加速 **13.04×**。设备端 500 文件分页搜索测试验证全量命中集合精确一致（125 个预期命中全部找齐、分页游标无丢无重）。
2. **`files_read_range` 字节预算 O(n²) 全表重算改为 O(1) 累加器**：
   - 原实现每读一行都执行 `linesOut.sumOf { JsonPrimitive(it).toString().toByteArray(UTF_8).size + 1 }`——每行都对已收集的所有行**重新做 JSON 转义序列化 + UTF-8 字节数组分配 + 求和**，500 行就是 12.5 万次临时字符串与字节数组分配。
   - 改为维护 `var usedBytesSum = 0`，仅对当前行计算一次 `elemBytes`（含单行截断收缩循环后的重算）并累加，比较式数值与原 `sumOf` 完全一致。既有紧 512 B 字节预算分页测试（实测 `maxBytesSeen=454 ≤ 512`）验证分页边界零漂移。
3. **`TurnPlan.toRequestMessages` 工具调用双重解码与二次拷贝消除**：
   - 原代码先 `decodeToolCallsStrict` 校验解析一次，随后 `entity.toAgentMessage()` 内部又对同一 `toolCallsJson` 执行一次宽松的 `decodeToolCalls`，再用 `.copy(...)` 覆盖——每条含工具调用的助手消息做**两次完整 JSON 解析 + 一次多余 `AgentMessage` 对象分配**，几十上百轮工具调用历史在每次请求构建时都会放大浪费。
   - 改为直接用已严格解析的 `strictToolCalls ?: emptyList()` 构造一次 `AgentMessage(...)`，附带 `contentBlocks` 与压缩场景 `reasoningContent`，零重复解析、零多余 `.copy`。
4. **Markdown AST 加权缓存（`MarkdownAstCache.kt`）消除长对话回滚重解析**：
   - 原 `MarkdownText` 每个 item 用 `remember(source) { parseMarkdown(source) }`，`LazyColumn` 滑出视口 item 销毁后再滑回必须重新完整解析 Markdown AST（标题/表格/代码块/列表递归解析）。
   - 新增进程内 `MarkdownAstCache`：纯 Kotlin `LinkedHashMap(accessOrder = true)` + 总字符预算（**≤ 2,000,000 字符且 ≤ 128 条**，同时受单条大小约束），跨 item 组合生命周期共享解析结果。无需在 App 任何地方手动清缓存（淘汰由权重自动完成）。
   - **实测**：JVM 30 次冷解析 **34.90 ms** vs 300 次缓存命中 **0.50 ms**；真实设备 Compose `LazyColumn` 120 条 Markdown 项测试（`LongChatScrollMemoryInstrumentedTest`）滚下去再按原索引倒序滚回来，Pass 2 重复解析次数 **`repeatParsesPass2 = 0`**（`missLoadsPass1=18`，仅视口内首次组合加载，Java 堆约 21.4 MB）。
5. **聊天图片缩略图降采样 + 字节加权 LRU（`ImportedContentView.kt`）**：
   - 原缩略图最长边 1024px 且未做统一内存上限缓存（一张 RGBA_8888 1024×1024 位图约 4 MiB，快速滑动多图消息极易触发 GC 抖动甚至 OOM）。
   - 缩略图最长边降为 **512px**（单张像素内存从最多 ~4 MiB 降到 ≤ ~1 MiB，聊天气泡显示尺寸下清晰度不变），并加 **8 MiB `android.util.LruCache` 按 `width*height*4` 字节计权**的进程级缓存，key 含文件路径/大小/修改时间/目标边长，文件更新自动失效。测试验证 30 张大图连续载入挤兑后缓存占用始终 `≤ 8 MiB`。
6. **PDF 页面缩略图 PNG 字节缓存（`PdfPageTool.kt`）**：
   - 新增 **6 MiB** 按字节加权 `LruCache<String, ByteArray>` 缓存 PNG 编码字节（`sizeOf = value.size`，不可变字节长度永不漂移；key 含 canonical path、文件长度、lastModified、页码与目标宽度），缓存命中时通过 `BitmapFactory.decodeByteArray` 直接解码出新位图，免去反复打开/关闭 `PdfRenderer` 和重渲页面（实测 50 次缓存命中共 **77 ms**，约 **1.5 ms/次**）。
   - **严格遵守 `renderThumbnail` 历史所有权契约**：返回给调用方的始终是调用方独占的新 `Bitmap`（调用方可以像 `DocumentEngineInstrumentedTest` 那样放心 `thumb.recycle()`）。初版曾缓存共享 `Bitmap` 实例直接外发，干净全量测试抓到 `DocumentEngineInstrumentedTest` 回收其返回值后导致缓存位图被回收、`LruCache.sizeOf` 记账失衡抛 `sizeOf() is reporting inconsistent results!`；改为只缓存不可变 PNG `ByteArray` 后彻底根治，并在测试里显式覆盖了「调用方 `recycle()` 返回值后再命中缓存、再 `clearThumbnailCache()`」场景验证安全。相比裸像素缓存，PNG 压缩字节体积也更小，同样 6 MiB 预算可缓存更多页。
7. **LaTeX KaTeX 静态资源字节缓存（`LatexRenderer.kt`）**：
   - 多个公式 WebView 同时 `shouldInterceptRequest` 加载 KaTeX css/字体/js 时，原先每次重新从 APK assets 解压读取并包装流。新增 **4 MiB** 字节预算 LRU 缓存资产 `ByteArray`，以 `ByteArrayInputStream` 快速返回，避免重复磁盘读取与 zip inflate。
8. **其它低分配微优化**：`FilesScreen` 时间格式化 `SimpleDateFormat` 改 `ThreadLocal` 复用（消除每次重组重复构造格式化器并保证线程安全）；`TrialFormatChecks` 的 Markdown 标题/表格分隔行正则改为对象级预编译；自检弹窗重跑计数器改 `mutableIntStateOf` 避免装箱。

---

## 五、主机（Windows 16 GB）内存安全优化与手动可选建议

### 5.1 我们实际做了什么（全部可逆、零系统配置改动）

- **测试模拟器限内存限核并强制无快照覆写**：`app/build/dev-tools/start_emu.py` 默认参数加固为 `-memory 2048 -cores 2 -no-snapshot-save -no-snapshot-load`（绝不 `-wipe-data`）。`run_v82_suite.py` 的 `ensure_emulator` 同样固定 2048 MB / 2 核。
- **严格串行构建**：整个过程中从未同时启动两个 Gradle 构建（隔离包与正式包构建永远分开先后执行），避免 Kotlin 编译进程 + 模拟器同时吃爆 16 GB 物理内存触发疯狂换页。
- **实测关闭测试模拟器后的物理内存回收**（只关闭我们自己的测试模拟器，关闭前确认正式 App 进程未在运行）：
  - 关闭前 `FreePhysicalMemory`：**1,568.8 MB**；
  - 关闭后 `FreePhysicalMemory`：**4,279.0 MB**；
  - **单次释放物理内存约 2,710 MB（≈ 2.65 GiB）**（原始记录 `host-memory-measurements.json`）。在测试收尾全部完成后，还会再次关闭模拟器并用官方 `gradlew.bat --stop` 停掉我们自己的 Gradle Kotlin 守护进程，进一步归还常驻堆内存（最终数值见下方「最终收尾记录」）。

### 5.2 为什么 Windows 显示的「已用内存」高不一定是问题

Windows 会把空闲 RAM 拿去做文件缓存（Standby）和内存压缩（Memory Compression），需要时自动释放；真正该看的是「可用内存（Available / FreePhysicalMemory）」和是否持续硬缺页换页。用 `taskkill` 强杀用户软件或用第三方「内存整理大师」强制清空工作集，只会让应用下次读写时重新换页、更卡，所以**我们坚决不用这类工具**。

### 5.3 给用户的「你自己决定、我们不代碰」省内存清单（只读审计结果）

以下是你电脑当前的开机自启项（我们**只读列出、一个都没改**；其中 `Ollama.lnk` 已是 `.disabled` 禁用状态，`SecurityHealth` 是 Windows 安全中心托盘图标，`LaunchiSecSPHttpd` 属于系统安全组件，均保持原样）：

| 启动项 | 作用 | 若你希望多留内存，可自己手动操作的位置 |
| --- | --- | --- |
| `OneDrive`、`cloudmusic`（网易云音乐）、`BaiduYunDetect`（百度网盘检测）、`Steam`、`PersonalStorage` | 云盘/音乐/游戏平台常驻后台与开机自启 | 任务管理器 →「启动应用」→ 右键「禁用」不用的项（完全可逆，不影响已安装软件，只是开机不自动跑） |
| `QQNT`（QQ 后台自启） | QQ 后台驻留 | 同上（禁用后需要时手动双击桌面 QQ 打开即可） |
| `WorkBuddy.WorkBuddy`、`ElhsinDesktopPet` | 你自己的桌面工作台与桌宠 Python 进程 | 如果长时间不用桌宠/WorkBuddy，右键它们自己的托盘图标退出即可释放其 Python/主进程内存 |
| `TX Mascot` | 华硕天选姬桌宠（开机自启） | 不需要桌宠常驻时可在任务管理器启动项禁用 |
| 当前正在运行的 Edge / 微信 / WorkBuddy / Qoder 等多窗口应用 | 浏览器多标签页与 Electron 应用占内存大头 | Edge 可在设置里开启「效率模式/睡眠标签页」，或关掉暂时不看的标签组；Electron 应用不使用时正常退出而非最小化到托盘 |

> 建议：不要动页面文件（pagefile）大小，也不要停 `Sysmain` 之外的内存相关系统服务；Windows 自动内存管理在 16 GB 上比手动激进调参更稳。

---

## 六、TDD RED/GREEN 证据索引与干净全量验证结果

### 6.1 RED → GREEN 归档日志（本机 `app/build/manual/overnight-2026-12-25/v82-2026-12-28/`，不入 Git）

| 测试批次 | RED 日志（修复前失败证据） | GREEN 日志（修复后通过） |
| --- | --- | --- |
| Bug 23–32 设备故障注入 12 项 | `v82-inst-red.log`（12/12 全 RED） | `v82-inst-targeted-green.log`（12/12 全绿） |
| Bug 33 预算对账与防零强转 + Bug 31 草稿恢复 JVM | `v82-jvm-red.log` | `v82-jvm-targeted-green.log`（含预算/草稿共 25 项） |
| JSON 深度 `StackOverflowError` 防护与模糊测试 | `v82-json-fuzz-red.log`（5 万层嵌套实测 `StackOverflowError`） | `v82-json-fuzz-green.log`（fuzz + harness/budget/CSV 125 项 0 失败 0 错误） |
| 附件磁盘清理泄漏 | `storage-leak-red.log` | `storage-cleanup-green.log` |
| 分配/搜索性能基准 | —（性能基准测试，前后 A/B 实测对比） | `ab-benchmark-jvm.log`、`v82-perf-targeted-green.log`、`long-chat-scroll.log` |
| HTTP/SSE 响应内存上限与行读取器 | 初版 `request(maxLineBytes+1)` 阻塞误吞多行被 `DeepSeekApiTest` 等当场抓出（23 项回归红）后重写 | `v82-http-limits-jvm.log`（71 项全绿）、`v82-jvm-linereader-opt.log`（49 项全绿 + 2 万行基准） |
| 跨环境压缩/预热摘要与缓存一致性追加审计 3 项 | `v82-crossenv-summary-red.log`（3/3 全 RED，含 `AppContainer` 装配在 `expectedDemoMode=true` 下构造 `DeepSeekModelProvider` 实锤） | `v82-crossenv-summary-green2.log`（3/3 全绿；相关回归共 28 项同批通过见 `v82-crossenv-summary-green.log`） |

### 6.2 并发与故障注入浸泡（Soak）与浸泡抓出的真实竞态

为排查纯单次测试难以暴露的并发时序抖动，在 2 GB / 2 核模拟器上对故障注入（Bug 23–33）、跨环境摘要一致性、内存与维护保护、磁盘清理、`SimilarPatternIntegrity`、`V81AcceptanceAndSearchIntegration`、`TrialConcurrency`、`TrialV72DataIntegrity`、`V81TrialIntegrity` 9 个测试类（合计 **53 个测试方法**）连续执行浸泡（首轮离线构建安装隔离包，后续直接 `am instrument`，不重复占用主机 Gradle 内存）。

浸泡真实发挥价值，抓到一处隐藏测试拆卸竞态：

- **第一轮浸泡**：第 1 轮全过，**第 2 轮**在 `V81AcceptanceAndSearchIntegrationTest#bug11_addExternalItemViaUiPreservesOriginalKeywordsMinCharsAndFailureCount` 抛出 `java.lang.IllegalStateException: Cannot perform this operation because the connection pool has been closed`（完整堆栈与 `SQLiteConnectionPool.close()` 因果链保存在 `v82-soak-round-2.raw.txt`）。
- **根因分析**：不是生产 DB 生命周期 bug（生产 `AppContainer.database` 随进程存活从不手动 close），而是测试拆卸顺序竞态——`createComposeRule()` 的宿主 Activity 与组合内容要到 JUnit `@Rule` 清理阶段（测试方法 `try/finally` **之后**）才销毁；`bug11` 等方法在 `finally` 里先执行 `container.appScope.cancel(); db.close()`，但 `RunAcceptanceSheet` 的 `observeItems` Flow 收集器属于 Compose 的 `LaunchedEffect` 作用域（不受 `appScope` 取消约束），`db.close()` 关闭连接池瞬间触发 Flow 失效重查，恰好撞上已关闭池。
- **同类模式系统清扫**：扫描全部 androidTest 中含 `setContent` 的方法，精确找出 **7 个文件、9 个测试方法**在方法内部 `finally` 中同时有 `setContent` 与 `db.close()`（`DeviceBridgeInstrumentedTest`、`V6AcceptanceInstrumentedTest`、`V81AcceptanceAndSearchIntegrationTest`（2 处）、`V8AcceptanceUiInstrumentedTest`、`TrialConcurrencyInstrumentedTest`、`V7AcceptanceInstrumentedTest`、`DocumentStudioInstrumentedTest`（2 处）），统一在这 9 处 `db.close()` 前插入 `runCatching { composeRule.setContent {} }` 与 `runCatching { composeRule.waitForIdle() }`——同步卸载组合、取消全部 Compose 收集协程后再关库，其它非 Compose 测试方法一行未改（diff 仅纯新增 18 行）。
- **修复后浸泡实测结果**：重跑 6 轮连续浸泡（首轮重新构建安装隔离包，第 2–6 轮直接 `am instrument`），**6/6 轮全部零失败通过**（第 2–6 轮每轮精确统计 53 项执行，累计 **6 × 53 = 318 次测试执行 0 失败**；各轮耗时分别为 60.7s / 40.4s / 39.7s / 39.5s / 51.6s / 52.9s，总计约 284.8 秒设备测试时间）。完整结果保存在 `v82-soak-rounds.log` 与 `v82-soak-summary.json`。
- **浸泡期间主机内存实测**：2 GB 限内存模拟器连续浸泡时，主机 `FreePhysicalMemory` 为 **1,710.7 MB**（物理总量 15,732.5 MB），未发生换页失控或 OOM。

### 6.3 干净全量离线验证（正式包与隔离包严格分开串行执行）

- JVM 单元测试（`:app:testDebugUnitTest --offline` 正式配置）：**240 项（44 个测试类），0 失败、0 错误、2 项既有条件跳过**（`exit=0`，最终复跑用时 21.4s；与按 HEAD `219 + 新增 21` 独立核算的 `@Test` 数量 240 完全一致。日志 `clean-jvm.log`）；
- 设备仪器测试（`:app:connectedDebugAndroidTest -PisolatedTest=true --offline` 隔离包）：干净全量 **222 项全部通过（0 失败、0 错误、0 跳过）**，`DatabaseMigrationTest` **10/10** 通过（`exit=0`，用时 279.1s；与按 HEAD `201 + 新增 21` 独立核算的 `@Test` 数量 222 完全一致。日志 `clean-inst.log`）；
- Lint（`:app:lintDebug --offline` 正式配置）：**0 Error、40 Warning、1 Hint**（`exit=0`，最终复跑用时 100.5s；与 V8.1 精确基线 `40 Warning / 1 Hint` 完全一致，唯一 Hint 为 `FilesScreen.kt:99` 既有 `AutoboxingStateCreation`，本轮零新增警告。日志 `clean-lint.log`）；
- 干净全量迭代过程诚实记录（全部离线串行，绝不并行两个 Gradle 构建）：
  1. **首轮干净设备全量**跑满全部 222 项：219 项通过，抓到 **3 个我们 V8.2 优化引入的真实回归**（这些类不在浸泡名单里，正是干净全量不可替代的价值）：①② `DemoExperienceInstrumentedTest` 与 `PermissionAndCompactInstrumentedTest`——测试向 `TaskCoordinator` 显式传自定义 `tools = { listOf(DemoShowcaseTool, ...) }` 但未开全局 demo，初版 `TaskCoordinator` 多加的 `!initialDemo` 过滤把调用方显式传入的 `DemoShowcaseTool` 删掉了；改为 `AppContainer.tools` 只返回纯 `ToolCatalog.tools`、由 `TaskCoordinator` 在 `initialDemo=true` 时追加 `DemoShowcaseTool` 且**绝不删除调用方 `tools()` 显式给出的工具**（生产演示工具仍完全由 `initialDemo` 快照决定，同时 100% 兼容显式自定义 `tools` 契约）；③ `PdfPageTool` 共享 `Bitmap` 缓存被 `DocumentEngineInstrumentedTest` 的 `thumb.recycle()` 回收污染（详见第四节第 6 条，已改为 PNG `ByteArray` 缓存返回独立新位图）。修复后先跑含污染顺序的 7 类 30 项定向测试 **30/30 全绿**（日志 `v82-fullsuite-3fail-fix-targeted.log`）。
  2. **第二次干净设备全量尝试**在已连续运行约 35 分钟（多轮浸泡+两次全量）的旧模拟器实例上中途遇到 **Android `system_server` 自身软重启**：崩溃缓冲区明确记录 `DeadSystemException: The system died`（`com.android.phone` 同时报 `DeadSystemException`）、新 `system_server` PID 变为 7583、`am_low_memory` 事件与 keystore2 Watchdog 超时，测试进程在 `PackageManager.getServiceInfo` Binder 回调中收到 `DeadSystemRuntimeException` 触发 JNI abort（仅跑到 127 项进程即终止）。这属于测试宿主机虚拟化运行时故障，不是应用断言失败（证据已存本机 `v82-system-server-restart-evidence.txt`）。
  3. **安全恢复后干净重跑**：不 wipe 数据关闭该降级模拟器并停止空闲 Gradle 守护进程，主机 `FreePhysicalMemory` 回升到 **5,811.2 MB**；启动全新 2 GB / 2 核模拟器（保留磁盘与正式数据），只读核验正式库 `(v10, 26, 141, 39, 0, 0)` 不变、清掉旧隔离包后，正式 JVM 全量、Lint、隔离包全量**全部在最终源码上重跑通过**，取得上面三项最终结果。
- 提交与推送：本地单个干净 commit（报告不内嵌自身 commit 哈希以避免自引用改变哈希；精确哈希与提交链接随交付摘要给出，并已通过 `git rev-parse HEAD` 与 `git ls-remote origin refs/heads/main` 双向比对一致），快进推送到 `https://github.com/Elhsin-Karte/DALYOKO` `main`（推送前核对远端 `main` 为当前 HEAD 祖先、无明文密钥、未暂存任何 APK/二进制文件）。

### 6.4 最终主机内存收尾记录

- 收尾清理顺序：隔离包仪器测试全部通过后，先卸载**仅隔离测试包**（`com.example.dalyoko.validation` 与 `.validation.test`），再次用只读副本核验模拟器正式包数据库：`user_version=10`、`conversations=26`、`messages=141`、`agent_runs=39`、`trial_groups=0`、`trial_adoptions=0`，与本轮测试前完全一致（正式包 `pm list packages` 只剩 `package:com.example.dalyoko`，未卸载、未清数据、未覆盖安装）。
- 确认正式 App 进程未运行（`pidof` 为空）后，通过 `adb emu kill` 关闭我们自己的测试模拟器，再执行官方 `gradlew.bat --stop` 停止我们自己的空闲 Gradle 守护进程：
  - 清理前主机 `FreePhysicalMemory`：**3601.8 MB**（清理后可用虚拟内存 16327.3 MB）；
  - 关闭模拟器后：`FreePhysicalMemory` **7373.1 MB**（本次关闭模拟器回收 **3771.3 MB**）；
  - 停止 Gradle 守护进程后最终：`FreePhysicalMemory` **8077.2 MB**（本次收尾累计净增可用物理内存 **4475.4 MB**，另可用虚拟内存 21716.8 MB）。
- 此前首轮测试后关闭模拟器的实测同样已记录：从 **1568.8 MB** 回升到 **4279.0 MB**（回收 **2710.2 MB**，约 **2.71 GB**）。
- 最终复核：**用户应用进程零关闭、注册表/启动项/页面文件/电源等系统设置零改动**；模拟器若重新启动仍保留原数据（无 `-wipe-data`），正式包仍是原版本。
