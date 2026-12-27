# DALYOKO 深度 Debug 报告（2026-12-27，试做后新一轮缺陷排查与修复）

## 一、范围与结论

本轮响应「继续debug」，在老大 V7.1 试做安全修复（提交 `1c83c4a`）之后继续静态审计 + TDD 动态复现非 V8 模块，共确认并修复 **5 组真实缺陷（对应 10 个修复前可稳定复现的行为断言失败点）**，全部先用失败测试复现（红）再最小修复（绿）。

- **未实施 V8**：老大文档 `KIMI-DALYOKO-V7.1-V8.md` 第三节 V8（部分完成验收、`files_glob`/`files_grep`/`files_read_range`）仍未实现。
- **数据库版本不变**：仍为 **Room v9**，零表结构迁移、无 SQL 变更；`executeBranch` / `adopt` 既有签名保持不变。
- **零新增 Gradle 依赖、零新增权限**：`AndroidManifest.xml`、`build.gradle.kts` 均未改动。
- **不冒用旧结果、不丢草稿/队列/附件**是本批修复的主线。
- 本地提交保存在 `main` 分支，**未执行 `git push`**；电脑未关机；全程离线（离线演示、假 Provider、合成文件），**零真实 API 调用**。

## 二、确认的 Bug 与修复明细

### 1. 持久调度器 `PersistentTaskScheduler` 并发 Job 注册表损坏与旧任务覆写新任务状态（P0/P1）

文件：`app/src/main/java/com/example/dalyoko/harness/PersistentTaskScheduler.kt`（`confirmAndRun` 第 192 行起、`recoverOnStartup` 第 166 行起、`stopTask` 第 267 行起）。

根因（多个叠加）：

1. 旧代码用 `LAZY` 协程 + `activeJobs.putIfAbsent(taskId, job)` + `if (prev != null && prev.isActive)`：
   - 已 `cancel()` 但仍在执行 `NonCancellable` 收尾的 `job1` 其 `isActive` 已是 `false`，但 `finally` 尚未执行、仍留在 `activeJobs` 中。此时立即重试 `confirmAndRun`：`putIfAbsent` **不会替换**已存在的旧 key 值（且 `prev.isActive == false` 绕过拦截）→ `job2.start()` 启动并在 DB 把状态置为 `RUNNING`，但 `activeJobs[taskId]` **仍指向已死的 `job1`**。
   - 后果：① `isActive()` 返回 `false`（执行器明明在跑）；② `stopTask` 调用 `activeJobs[taskId]?.cancel()` 取消的是死掉的 `job1`，**正在跑的新任务协程根本收不到取消**（若 `stopper` 之外有自定义 executor 就会继续跑）；③ `finally { activeJobs.remove(taskId) }` 无条件按 key 删除，会误删后来任务写入的 map 项。
2. 旧 `job1` 的 `catch (CancellationException)` 收尾块只检查数据库 `state == RUNNING` 就写入 `INTERRUPTED`：当 `job2` 已经启动并把状态置为 `RUNNING` 时，慢一步的旧 `job1` 收尾会把 **`job2` 的 `RUNNING` 覆盖成 `INTERRUPTED`**。
3. 后台唤醒 `PersistentTaskJobService` → `BackgroundWakeCheck.run()` 调用 `recoverOnStartup()` 时**不区分进程内正在运行的任务**（而 `RUNNING` 状态下 `lastRunId` 按设计为 `null`，防止崩溃恢复冒用旧 run）→ 进程内正常运行的任务被误判为「上次进程未确认结束」改成 **`RESULT_REVIEW`**。

修复：

- 原子注册：`synchronized(activeJobs)` 内检查 `containsKey` 并写入新 `job`，未注册成功立即 `job.cancel()` 并返回 `false`，不再依赖 LAZY job 的 `isActive`。
- 按实例清理：`finally { activeJobs.remove(taskId, self) }`（只移除自己，绝不动后来的 job）；`stopTask`/`deleteTask` 先从 `activeJobs` 原子摘除目标 Job 再 `cancel()`。
- 代际（身份）保护：协程内持有 `self: Job`，进入 `RUNNING` 前、`CancellationException` 收尾前、正常结束落状态前均校验 `isCurrentJob(taskId, self)`（即 `activeJobs[taskId] === self`），过期 job 绝不写库覆盖新 job。
- `recoverOnStartup()` 跳过 `activeJobs.containsKey(t.id)` 的本进程活动任务。

### 2. 定时任务执行失败却拿「历史最近 COMPLETED run」冒充成功（P0 假成功）

文件：`app/src/main/java/com/example/dalyoko/AppContainer.kt` `executeScheduledTask`（第 184 行起）。

根因：旧代码 `val finalRun = run ?: db.agentRunDao().observeAll().first().filter { it.conversationId == cid }.maxByOrNull { it.startedAt }`。当 `TaskCoordinator.execute` 在 `commit` 之前失败（profile 已删除/失效、API key 缺失、发送快照准入失败等，`saved == false` 不落 run 行）时，本次 `runId` 查不到，就回退捞该会话**历史最近一次 run**；若那次是 `COMPLETED`，本次失败任务会被标记为 **`COMPLETED` 并挂上旧 `lastRunId` / `lastResultNodeId`**。此外旧代码在检查会话是否忙碌之前就切换 `currentLeafId`，且取消时不等待内部 run 收尾就抛出。

修复：

- 彻底删除 `observeAll()` 历史 run 兜底：只查本次 `runId` 对应的 `finalRun`；查不到则返回 `RESULT_UNKNOWN`（进入 `RESULT_REVIEW`），原因写明「本次运行未生成持久化记录……绝不冒用历史运行结果」。
- 入口先检查 `taskCoordinator.busy(cid)` 再考虑切换分支锚点，避免挤占用户正在运行的会话分支指针。
- 取消与超时分支先 `taskCoordinator.stop(cid)`，并在 `NonCancellable` 下有界等待内部任务真正停止后再返回，降低立即重试撞车的概率。

### 3. 持久化队列任务附件被静默丢弃 + 入队失败吞异常丢草稿（P1 附件丢失）

文件：`app/src/main/java/com/example/dalyoko/ui/chat/ChatViewModel.kt`（`enqueueCurrentDraftToPersistentSchedule` 第 1168 行起、`deleteScheduledTask` 第 1243 行起）与 `AppContainer.executeScheduledTask`。

根因：

- 菜单「草稿加入持久队列（重启可恢复）」旧代码把草稿暂存附件的 `id` 数组写进 `attachmentRefsJson`，但 `executeScheduledTask` 只从 `attachmentDao`（**已提交消息**的附件表）里 `filter { it.id in refs }`。草稿暂存附件尚未随消息提交，根本不在 `attachmentDao` 中 → **用户附上的文件被 100% 静默丢弃**，任务空手执行。
- 而且暂存原件在 `cacheDir/drafts`，即使找到了路径，`commit` 首次成功后会删除 `draftRoot` 下的暂存原件，第二次重试附件也会丢。
- 旧 `enqueueCurrentDraftToPersistentSchedule` 先把 `draft`/`staged` 清空再用 `runCatching { ... }` 吞掉一切异常：入队一旦失败，草稿和附件无声消失且不报任何错误。

修复：

- 入队前把暂存附件复制到持久目录 `filesDir/scheduled-drafts/<batchId>/<attachmentId>` 并校验大小一致，`attachmentRefsJson` 写入完整描述对象（含 `localPath`、`fileName`、`mimeType`、`sizeBytes`、`isImage`），**不改表结构**（仍存原 TEXT 列）。
- 解析端同时兼容旧的字符串 id 数组（查 `attachmentDao`）与新的对象描述（校验 canonical 路径必须在 `scheduled-drafts` 根目录内、文件存在且大小匹配）；任一附件缺失立即返回 `RESULT_UNKNOWN` 并列出缺失文件名，**绝不静默丢附件执行**。
- 持久副本不在 `cacheDir/drafts` 下，`commit` 不会删除它，因此同一任务可多次重跑且附件完整（测试已验证连跑两次均落附件）。删除持久任务时（`deleteScheduledTask`）顺带清理属于它的 `scheduled-drafts` 批次目录（含 canonical 包含检查）。
- 入队成功后才清空草稿与暂存列表（带等值保护）；失败时清理批次目录、保留草稿与附件并写入 `localError` 明确告知。

### 4. 发送在「写库 commit 前」失败导致草稿被吞 / 队列消息消失且附件副本被删（P1 数据丢失）

文件：`app/src/main/java/com/example/dalyoko/ui/chat/ChatViewModel.kt`（`uncommittedSends` 第 97 行起、`admitAndStart`、`attemptQueueHead`、`scheduleQueueCleanup`、`handleUncommittedFailure`）及 `interruptAndSendDraft`（第 652 行起）。

根因：

- `prepare()` / `attemptQueueHead()` 在异步 `coordinator.start(plan)` 刚返回 `true` 时，立刻 `dequeueOnly(snapshotId)` 从队列表删除记录，`prepare` 同时清空 `draft` 和 `staged`；但真正把用户消息写进 `messages` 表是在后台协程 `execute → commit` 中。
- `commit` 之前还有发送快照准入复核（`admitForExecution` 会复查 policyRevision、分支锚点、凭据版本）、profile 存在性、非 DeepSeek 文档限制、`resolveKey` 等多个可能抛错的步骤；一旦此处失败，`TaskCoordinator` 不落 run 也不落用户消息（保持不产生空白会话的既有契约），而用户草稿已被清空、队列项已被出队——**消息彻底丢失，只剩一个瞬时错误提示**。
- `scheduleQueueCleanup` 原先在 `st.saved || !st.running` 时无条件删除 `queued-drafts` 下的附件目录，即使消息根本没提交成功，附件副本也被删掉，用户想重发都没有文件。
- `interruptAndSendDraft`（⚡ 打断发送）在清空草稿后等待旧任务停止（`awaitNotBusy` 超时 4 秒）超时 early-return 时，**漏掉了恢复草稿和暂存附件**（其余失败分支都有恢复代码，唯独这条漏了）。

修复：

- 新增 `uncommittedSends` 跟踪已 `start` 但尚未确认 `saved` 的运行（按 `runId` 精确匹配，`ConcurrentHashMap.remove` 保证只处理一次；注册后立即重读最新 `TaskState` 消除「运行已在注册前完成」的竞态）。
- 当某次运行结束且 `!st.saved`（消息未落库）时：
  - 普通发送（`insertUser=true`）：在草稿/暂存为空时恢复原文与附件列表，并显示 `localError` 说明未写入原因（`retry` 不重复填充输入框）。
  - 队列消息：重新写回 `queued_sends` 行并把快照标为 `PAUSED`（带明确 `pauseReason`），不会自动死循环重发，也不会从队列界面消失；用户在队列卡片点「复核发送」即可重发（已测重发成功且附件字节完整落库）。
- `scheduleQueueCleanup` 仅在确认 `st.saved == true`（用户消息已提交、`commit` 已把附件拷入 `chat-files`）后才删除 `queued-drafts` 临时副本目录。
- `interruptAndSendDraft` 等待超时分支补齐草稿与附件恢复。

### 5. 分支试做同一分支并发执行互相覆盖 + 试做页无停止入口（P1 并发与可用性）

文件：`app/src/main/java/com/example/dalyoko/harness/trial/TrialManager.kt`（第 346–351 行）与 `app/src/main/java/com/example/dalyoko/ui/trial/TrialStudioScreen.kt`（`actionJob` 与第 304 行按钮）。

根因：

- `TrialManager.executeBranch` 没有分支级互斥。同一 `branchId` 被并发调用两次时：两个独立 `attemptId` 同时置 `RUNNING`、共用同一 `trialConversationId` 与同一组 `trial_file_changes` / `trial_branches` 行；后跑失败（例如第二次 commit 撞分支锚点「分支已改变」）的那次会先把 `trial_branches` 写成 `FAILED`，而第一次其实还在运行，之后两者又交叉覆写增量差异与结果摘要。UI 的 `busy` 标志只挡同一页面内的点击，挡不住直接调用或跨页触发。
- `TrialStudioScreen` 运行试做时只显示一条进度条，用户想停只能退出页面，没有「停止试做」按钮。

修复：

- `executeBranch` 公共签名不变，内部通过按 `branchId` 划分的 `Mutex` 串行执行 `executeBranchInternal`：不同分支 A/B 仍可并行（「并行运行 A 与 B」不受影响），同一分支重复触发则排队串行、每次重新读取最新分支与基准状态。
- `TrialGroupDetail` 跟踪当前 `actionJob`，运行中显示「停止当前试做」按钮：取消当前动作协程 → 触发 `TaskCoordinator.stop` → `executeBranch` 的 `NonCancellable` 收尾落库 `STOPPED`、持久化可确认部分增量并清理沙盒。离开页面取消 `rememberCoroutineScope` 的行为保持不变。

## 三、TDD 红绿证据

测试文件（全部在隔离包 `com.example.dalyoko.validation` 执行，合成数据、无 MockWebServer 上设备）：

- `app/src/androidTest/java/com/example/dalyoko/harness/HarnessAndQueueBugfixInstrumentedTest.kt`：**9 个用例**。
- `app/src/androidTest/java/com/example/dalyoko/harness/trial/TrialConcurrencyInstrumentedTest.kt`：**2 个用例**（含 Compose UI 实测点击「停止当前试做」）。
- 为支持测试注入自定义 `TaskCoordinator` / `TrialManager`，仅添加了默认参数等于原行为的测试接缝（`ChatViewModel` 尾部 `coordinatorOverride: TaskCoordinator? = null`；`TrialGroupDetail` 改 `internal` 并追加默认 `manager: TrialManager = container.trialManager`），红测前这些接缝不改变任何生产行为，因此红测失败全部来自行为断言而非编译错误。

红测记录（归档于本机 `app/build/manual/overnight-2026-12-25/debug-2026-12-27/`）：

| 用例 | 修复前结果 | 关键证据 |
|---|---|---|
| `schedulerCancelledJobRegistryCannotOrphanNextRunningJob` | RED（断言失败） | 第二个执行器运行时 `isActive()` 却为 false |
| `schedulerStaleCancelledJobCannotOverwriteNewJobRunningState` | RED（断言失败） | 期望 `RUNNING`，实际被旧 job 收尾覆盖成 `INTERRUPTED` |
| `schedulerRecoverOnStartupLeavesLiveInProcessTaskRunning` | RED（断言失败） | 期望 `RUNNING`，实际被 `recoverOnStartup` 改成 `RESULT_REVIEW` |
| `scheduledTaskFailureBeforeCommitNeverReusesOldCompletedRun` | RED（断言失败） | 本次未落库失败却被标 `COMPLETED`（Actual: COMPLETED） |
| `scheduledTaskDurableAttachmentsPreservedAcrossRunsAndMissingRefsRejected` | RED（断言失败） | 定时任务附件落库数 expected 1 but was 0 |
| `interruptAndSendDraftTimeoutRestoresDraftAndStaged` | RED（断言失败） | 打断超时后草稿 expected「打断超时也不能弄丢的草稿」but was `""` |
| `prepareFailureBeforeCommitRestoresDraftAndAttachments` | RED（断言失败） | 提交前失败后草稿 expected「不能被吞掉的提问」but was `""` |
| `queueDrainFailureBeforeCommitRequeuesPausedItemAndKeepsFilesAndCanResend` | 首轮因夹具提前删原件误在准入前暂停；修正夹具后单跑 **RED（断言失败）** | 确认已进入 coordinator 并 `FAILED` 后，队列行 expected 1 but was 0（被静默出队吞掉） |
| `sameBranchConcurrentExecuteBranchRunsSerializedWithoutStatusClobber` | RED（断言失败） | 同分支同时进入执行器的并发度 expected 1 but was 2 |
| `trialStudioStopButtonCancelsParallelBranchesAndMarksStopped` | RED（断言失败） | 找不到「停止当前试做」节点 |
| `schedulerConcurrentConfirmStartsExecutorAtMostOnce` | 修复前后均 PASS | 作为并发「最多一个受理者」不变量守护测试保留 |

即 **10 个真实缺陷复现断言全部 RED → 修复后 11/11 全部 GREEN**。原始 XML 归档在 `debug-2026-12-27/red-xml-*`（队列用例以 `red-xml-queue-rerun` 修正夹具后的断言失败为准），绿测 XML 在 `green-xml-*`，另有 `RED-SUMMARY.txt` 汇总。

## 四、最终干净全量验证（按顺序串行、离线、正式与隔离分开调用）

使用 `GRADLE_USER_HOME=D:\Android\DALEKO-work\.gradle-home`、wrapper Gradle 9.6.0、`--offline`：

1. 正式 JVM 单测：`gradlew.bat :app:testDebugUnitTest --offline`（执行前删除 `app/build/test-results/testDebugUnitTest`）→ **213 项，0 失败、0 错误、2 项既有跳过**（XML 计数核实）。
2. 隔离包全量设备测试：`gradlew.bat :app:connectedDebugAndroidTest -PisolatedTest=true --offline`（无 class 过滤参数，执行前删除 `app/build/outputs/androidTest-results`）→ **147 项，0 失败、0 错误、0 跳过**（`136 + 11 = 147`，XML 计数核实；设备 Pixel 7 API 36 / Android 16 **x86_64 模拟器**）。
3. 正式 Lint 与构建：`gradlew.bat :app:lintDebug :app:assembleDebug --offline` → **0 Error（40 Warning、1 Hint，与修复前基线一致，新增代码 0 告警）**，`assembleDebug` 成功。
4. 正式 APK 覆盖安装：`adb install -r`（未卸载 `com.example.dalyoko`、未清数据）：
   - 归档文件：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v7.1-fix2-room9.apk`
   - 大小：**24,061,275 字节**（约 22.95 MiB）
   - SHA-256：**`83277f28f0c344a52721151d2ce1b7f2000b6cd3d3b184cf7d40265dcc579223`**（设备内 `base.apk` 哈希与字节数完全一致）
   - 安装前后正式库（`exec-out run-as cat` 拷副本到本机只读核对）：`user_version = 9`，`conversations = 26`、`messages = 141`、`trial_groups = 0`、`trial_adoptions = 0`、`scheduled_tasks = 0`、`queued_sends = 0`，**前后完全一致**。
5. 正式包只读 UI 走查（向正式库写 0 条测试数据，走查后 DB 计数再次核对不变）：侧栏、分支试做页、既有会话页、聊天菜单（含「创建分支试做」与「草稿加入持久队列」）、跨应用与提醒页均正常渲染。截图在 `app/build/manual/overnight-2026-12-25/debug-2026-12-27/screenshots/`。「停止当前试做」按钮的真实点击、取消与沙盒清理已在相同代码的 Compose 仪器测试中实测通过（正式包演示模型响应极快，未在正式包手工抢点时序）。

## 五、边界与未做事项（诚实声明）

- **arm64 物理真机未由代理测试**：代理只能操作 `x86_64` 模拟器 `emulator-5554`，未触碰用户实体手机。
- **未调用真实 API、未读 API key 或聊天正文、未读 DSH token、未改 `.dsh`/`phone-engine/`/防火墙或系统配置**。
- 试做停止按钮在离线演示下响应极快，正式包走查未人为制造长任务去点它；其点击行为由 Compose 仪器测试覆盖（两个分支均收到取消、落库 `STOPPED`、无残留非空沙盒目录）。
- 持久任务队列在任务进入 `RUNNING` 期间仍将 `lastRunId` 保持为 `null`（刻意保留的安全设计），这样进程若真崩溃被杀，重启恢复会进入 `RESULT_REVIEW` 让人核对，而不会把上一轮 `COMPLETED` 的旧结果错挂到本轮任务上。
- 老大 V8 第三节、真实 DSH 接入 `SessionBackend`、付费基准测试、推送 GitHub 均未授权，本轮未做；电脑未关机。
