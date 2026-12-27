# DALYOKO V7.1 修复报告（对应老大任务书 `KIMI-DALYOKO-V7.1-V8.md`）

- 日期：2026-12-27（北京时间）
- 实施范围：**只实施任务书第一节与第二节 V7.1**；第三节 V8「部分完成与成果验收 / `files_glob` 等新工具」**未实施**。
- 基线与提交：
  - 老大指定基线：`343e577`（`main` 分支）。开始本轮前工作区存在上一批已验证的「设备桥与提问卡修复」未提交成果，按老大「保留其他人的工作」要求先单独保存为本地提交 **`e8e6ac7`**（含 `KIMI-DALYOKO-V7.1-V8.md` 任务书本身），未丢弃、未改动他人文件。
  - 本轮 V7.1 修复为**独立本地提交**（见交付消息给出的 commit hash），**未执行 `git push`**，等待用户决定是否上传 GitHub。
  - **本次 V7.1 修复提交未修改 `AndroidManifest.xml`，未新增任何设备权限，未新增 Gradle 依赖**（`build.gradle.kts` 未动）。
- 测试边界：全部使用合成工作区、假 Provider 或离线演示；未读取私聊/密钥/用户工作区原件、未调用真实付费 API；未卸载正式应用或清库（仅 `adb install -r`）。未修改 DALEKO、`DALEKO-work` 源码、桌面 DSH、`phone-engine/`。电脑未关机。

---

## 一、TDD 复现前后证据（先写失败用例）

证据目录：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\v7_1_fix\`

### 修复前（红灯复现，`repro-before/`）
- 用例：`app/src/androidTest/java/com/example/dalyoko/harness/trial/TrialV71SafetyInstrumentedTest.kt` 中的 9 个复现测试，全部只调用修复前已有的公开 API，在未修改试做核心代码上于隔离包 `com.example.dalyoko.validation` 运行。
- 结果：**9 项运行，9 项失败（0 error），全部是真实病灶断言失败**。文件：`repro-before/repro-gradle.log`、`repro-before/TEST-repro-before.xml`、摘要 `repro-before/repro-summary.txt`。
- 逐条对应病灶实测原文摘要：
  1. `p01_file201BeyondCopyLimitIsNeverDeletedAndAdoptCannotDeleteIt`：多级目录 201+ 文件下，旧 `DELETED` 记录直接调 `adopt()` 返回 `已完成整文件采用 → 真实工作区` 并删掉真实文件。
  2. `p01_unreadableAndMissingSandboxFileNeverMarkedDeleted`：沙盒内文件缺失/不可读被写成 `changeType=DELETED`。
  3. `p01_cumulativeLimitSkippedAndDeltaPersistFailureIsVisibleNotCompleted`：累计超 32 MiB 未复制的 `b8.bin` 被判 `DELETED`。
  4. `p02_invalidOrSymlinkSandboxNeverFallsBackToDefaultWorkspace`：默认工作区同名原件 `expected:<ORIGINAL_DEFAULT_CONTENT> but was:<SHOULD_ONLY_BE_IN_SANDBOX>`——无效沙盒回退默认区并被改写。
  5. `p02_outputIndexUsesSandboxBytesNotDefaultWorkspaceSameNameFile`：产物索引大小 `expected:<31> but was:<1>`——索引读了默认区 1 字节同名文件而非沙盒 31 字节文件。
  6. `p1_rerunTwiceDoesNotBreakCommitAndFailedRunDoesNotReuseOldAnswer`：连续重跑 A 第 2 次 `expected COMPLETED but was FAILED`（`isNew=true` 固定导致会话提交 CAS 冲突失败）。
  7. `p1_staleAssistantRowNotInjectedIntoFailedBranchResult`：失败结果 `resultSummary` 变成 `上一轮的旧回答绝不能复用`（旧 assistant 消息冒充当轮结果）。
  8. `p1_cancelLeavesNoRunningStateOrSandboxResidue`：取消后等待 5 秒超时，分支状态永久卡在 `RUNNING` 且沙盒未清理。
  9. `p1_budgetStoppedAndSkippedNeverGreenPass`：`BUDGET_STOPPED` 验证项 `passed=true`（UI 绿色 `[通过]`）。

### 修复后（全绿证据）
- 同一文件扩至 **14 项测试全部通过（0 失败）**，`DatabaseMigrationTest` 全类 **9 项全过**，`V7AcceptanceInstrumentedTest` 全类 **4 项全过**（定向日志见 `after-targeted-*.log` 与 `v7_1_fix` 构建日志，最终全量见 `full-logs/`）。

---

## 二、修复实现清单与验收映射

### P0-1 未复制的文件不能被判成已删除（放行条件逐条达成）
- **冻结基准与清单**：`createTrialGroup` 在创建试做组时一次性冻结来源基准（同时只记录一次来源工作区标识 `sourceWorkspaceKey`：`demo` 或 `default`）。冻结时把文件写入独立持久目录 `files/trial-results/baselines/<groupId>/` 并记录版本 `versionTag` 与逐文件状态到 `trial_baseline_files`（`included`、SHA-256、`sizeBytes`、`skipReason`）。一组只冻结一次；之后 A、B 沙盒一律从该冻结基准目录复制，两个分支从同一基准开始。
- **复制与比较边界**：
  - 上限保持：最多复制 **200 个文件**、累计 **32 MiB**，单文件上限沿用 `MAX_SNAPSHOT_BYTES`（4 MiB）。
  - `WorkspaceFiles.list` 单目录本身最多返回 200 项（`truncated=true`）：枚举时显式检查 `listing.truncated` 并记录跳过原因，未枚举子项绝不视为删除；目录遍历抛错同样记入跳过原因列表而非 `continue` 静默漏掉。
  - **只有 `included=true` 且成功复制进本次沙盒的文件**参与 `MODIFIED` 比较；**只有本次独占沙盒中新增且不属于纳入基准集的路径**（即本次运行受控文件工具新建）参与 `CREATED` 记录。跳过文件一律不写增量行，绝不进入 `DELETED`。
  - **代码中彻底移除了生成 `DELETED` 的分支**：沙盒内文件缺失/不可读一律记入本次运行时跳过原因（存入 `trial_attempts.skippedJson`），按跳过处理。
- **执行层拒绝删除写回**：
  - `adopt()` 入口最前面检查 `sourceChange.changeType == DELETED` 直接返回 `success=false`（**旧 `DELETED` 记录绕开按钮直接调 `adopt()`、`confirmConflict=true`、目标为工作区或分支，也一律拒绝，绝不调用 `baseWs.deleteFile` 或写入 `DELETED` 行**）。同时移除了 `adopt` 内所有 `deleteFile` 分支与写 `DELETED` 分支。
- **跳过项界面可见**：`文件差异与采用` 页顶部固定「跳过/未纳入比较项（N）」卡片列出每项路径与具体原因（超 200 上限/超 32 MiB/单文件超 4 MiB/不可读/复制中断/目录截断或遍历失败/沙盒缺失），`对比总览` 验证结果里也含「跳过验证汇总」琥珀色计数项。
- **增量落库失败可见**：增量替换用 `db.withTransaction` 原子执行（失败整体回滚保留旧已落库增量，不出现半截增量），异常捕获后记 `deltaError="增量落库失败：..."`，分支与 `trial_attempts` 状态标 `FAILED`（或取消/超时叠加时 `RESULT_REVIEW`），绝不显示 `COMPLETED`，`error` 字段包含具体失败原因。测试用真实 SQLite trigger 制造 `trial_file_changes` 插入失败已验证。
- **原件全链路不变**：隔离测试在 5 个子目录安排 225 个可枚举文件（每子目录 45 项 < `list` 200 上限），确认第 201 个（`lvl1/d4/f_20.txt`）在 `trial_baseline_files` 中 `included=false`、前 200 个 `included=true`；试做、强制 `DELETED` adopt 尝试后全部 225 个原件 SHA-256 逐一比对完全一致。

### P0-2 沙盒不可用必须停止、同一工作区标识贯穿（达成）
- **禁止回退**：`TaskCoordinator` 在 `commit` 后、任何文件工具/模型执行前通过 `openRequiredCustomWorkspace` 打开指定 `customWorkspaceRoot`：空串、路径指向普通文件、目录符号链接、无法创建或**写入探测失败**一律抛异常，run 以 `FAILED` 结束并把原因写入 `agent_runs`/`tasks`，**删除了原来的 `runCatching { WorkspaceFiles(...) }.getOrNull()` 回退写法**，绝不回退 `appWorkspace` 或 `demoWorkspace`。
- **同一沙盒标识贯穿各阶段**：
  - 读取/修改/快照：`baseTools` 中 `files_list/files_read/files_write/files_edit` 重绑定到同一个 `customWs` 实例；`SnapshottingTool` 从 `delegate.workspaceProvider` 取到同一 `customWs` 做写前快照与原子写入；`approve` 的 `writeWs`、`approvedHashes` 使用 `customWs`。
  - 审批提示与预览：`TaskApproval` 新增可选 `customWorkspaceRoot`，审批时 `workspaceKeyAtPrompt` 对沙盒使用 `"custom@<canonicalRoot>"`（防陈旧校验同口径比较）；`ApprovalHost` 的 `computeEditPreview` 优先用 `request.customWorkspaceRoot` 打开沙盒工作区做 Diff 预览，不再预览默认工作区同名文件。
  - 产物索引：`recordFile` 在 `customWs != null` 时只从 `customWs` 读取文件字节与大小（读不到不写默认区索引），并把真实字节持久化到 `files/trial-results/run-outputs/<runId>/<rel>`，`output_files.workspaceId` 记为 `"run-outputs/<runId>"`。
  - 任务记录页产物卡片：对 `"run-outputs/..."` 使用专用 `RunOutputDurableCard`（`resolveDurableRunOutput` 严格限定在该持久目录内 canonical 解析），**不使用会在 app/demo 间回退的 `WorkspaceFileLinkCard`**。文件缺失时显示「产物持久副本不可用，不会打开同名工作区原件」并禁用打开/预览/另存按钮。
- **演示试做从演示区取基准**：`TrialManager` 新增可选 `demoWorkspaceProvider` / `demoModeProvider`（`AppContainer` 已接入），创建组时记录 `sourceWorkspaceKey`，之后执行、差异解析、`adopt` 基准重验、写回目标与 `undoAdoption` 全部按该冻结标识取同一来源工作区。外部运行模式后续变化也不会让已冻结的 demo 组串到正式区（测试已验证切换 flag 后 adopt 仍写 demo 区、正式区同名文件逐字不变）。
- **清理临时目录前持久化与可验证来源**：在 `NonCancellable` 收尾中先把本次 `MODIFIED`/`CREATED` 文件字节快照原子写入 `files/trial-results/branch-files/<branchId>/`，同时持久化增量到 `trial_file_changes` 与尝试记录到 `trial_attempts`，最后才删除独占沙盒目录。
- **结果卡持久内容与不可用提示**：结果卡文件写在 `trial-results/<branchId>/` 持久目录；`openResultFile`、`shareResultFile`、SAF `另存` 均先检查 `File(card.filePath).isFile`，缺失时明确提示「结果卡持久文件不可用」并中止，绝不回退打开任何同名文件；预览弹窗对缺失文件显示不存在。`resolveBranchFileContent` 优先从冻结基准 + 持久 segments 精确重建，缓存丢失时不匹配则读持久副本，仍无则返回 `null`（UI 标格式未过/不可用），不拿实时工作区同名文件冒充分支修改内容。

### P1 重跑、取消和中断恢复（达成）
- **一次冻结**：创建组即冻结共同来源节点关联的基准清单、文件版本 `versionTag`、`sourceWorkspaceKey` 与共享预算池；运行中途外部修改实时基准工作区不会进入沙盒或分支 diff（测试验证 A 运行时外部改 `doc.md` 不产生 `doc.md` 分支增量）；采用前仍对来源工作区当前文件 SHA-256 与 `baseHash` 重验，`baseChanged` 默认拒绝写回返回冲突预览保留原件，只有用户显式确认才合入。
- **每次独立 `attemptId`**：每次 `executeBranch` 生成新 `attemptId`（`UUID`）写入 `trial_attempts`，关联本次 `runId`、`costMicros`（仅汇总 `budgetDao.getByRun(本次runId)`）、`resultSummary`、`resultMessageId`、增量落库标志与跳过列表。`runBranchExecutor` 调用次数每次执行严格为 1。
- **重跑会话提交修复**：首次会话不存在用 `isNew=true, expectedLeaf=null`；重跑会话已存在用 `isNew=false, expectedLeaf=当前会话 currentLeafId`、`userMsg.parentId=currentLeafId`——不再触发 `commit` 的 `分支已改变` CAS 拒绝（测试连续重跑 A 两次均 COMPLETED 且第二次拿到全新回答）。
- **保留上一轮成果但不冒用**：回答只取 `execResult.summary` 或**本次 `runId` 严格匹配的 COMPLETED assistant 消息**（移除了旧 `findLastAssistantResult` 的「任意 assistant 兜底」与 `?: branch.resultMessageId` / `?: branch.runId` 复用）；失败且无本轮输出时 `resultSummary=""`、`resultMessageId=null`。上一轮成功成果完整保存在 `trial_attempts`（界面标「历史成功成果（非本轮冒充）」单独展示）。
- **归属校验**：`executeBranch` 校验 `branch.groupId == groupId`（跨组执行直接抛错拒绝）；`adopt` 校验 `targetBranch.groupId == sourceBranch.groupId`（跨组采用返回 `success=false` 拒绝误合入）；运行中（`RUNNING`）来源分支拒绝采用不确定内容。
- **取消/超时停止→等待→保存→清理顺序**：`AppContainer.executeTrialBranchRun` 在取消与超时时先 `taskCoordinator.stop(cid)`，并在 `NonCancellable` 中轮询等待底层 run `busy` 结束（最长 20 秒保护）后再返回/抛出；`TrialManager` 在 `NonCancellable` 中计算并原子落库可确认部分增量与终态（取消 `STOPPED`、超时 `RESULT_REVIEW`）、写持久快照，最后 `trialDir.deleteRecursively()`（重试 2 次）清理独占沙盒。测试验证取消后分支不再 `RUNNING` 且无沙盒文件残留。
- **结果不确定与重启恢复**：超时与增量落库异常进 `RESULT_REVIEW`（新增 `TrialStatuses.RESULT_REVIEW = "RESULT_REVIEW"`，不改动原有常量值）。`TrialManager.recoverOnStartup()`（`AppContainer.init` 已在 `appScope` 启动）把所有遗留 `RUNNING` 尝试/分支标为 `RESULT_REVIEW` 待核对并清理孤儿 `attempt-*` / 旧格式沙盒子目录，**绝不调用 `runBranchExecutor`、不重发模型、不续费、不重复写文件**（测试断言恢复前后 executor 调用计数零增长、历史成功尝试仍可查）。
- **预算停止与跳过不标绿**：`TrialVerificationItem` 新增 `level`（`PASS`/`WARN`/`FAIL`，末尾默认参数兼容）。`BUDGET_STOPPED`、中断、`CREATED` 未运行、`RESULT_REVIEW`、跳过文件格式验证、跳过汇总均为 `WARN`（UI 琥珀色 `[提示]`，标签写明「预算停止（不标记通过）」「跳过验证」等，**绝不显示绿色 `[通过]`**）；只有 `COMPLETED` 且文件格式实际通过的项目为绿色 `PASS`。

### 迁移与兼容性（第二节要求）
- **Room v8 → v9 增量迁移**：`AppDatabase.version = 9`，新增 `TrialV9Entities.kt`（3 张表）与 `TrialV9Daos.kt`，`MIGRATION_8_9` 只用 `CREATE TABLE IF NOT EXISTS` 与 `CREATE INDEX IF NOT EXISTS`（无 SQL `DEFAULT` 子句、不 `ALTER` 旧表、不删表），注册进 `AppDatabase.build` 的 `addMigrations`。旧消息、预算池/账本、审批与 `trial_*` 旧成果行全部保留。
- **入口签名兼容**：`executeBranch(groupId, branchId)` 与 `adopt(sourceBranchId, targetBranchId, relativePath, segmentIndices, confirmConflict)` 签名完全不变；`TrialManager` 构造仅在末尾追加带默认值的新可选参数；`TrialBranchEntity`、`TrialFileChangeEntity`、`trial_groups` 等旧表结构零改动。
- **旧试做保护**：v8 迁移前存在的旧组没有 `trial_baselines` 行——可正常查看差异与生成/导出结果卡，但直接调用 `adopt()` 一律返回 `success=false` 并提示「写回前请重新创建并运行试做」；旧组首次 `executeBranch` 重新运行时会冻结新基准并恢复可安全采用（若冻结目录已存在但不完整或丢失则 fail-closed）。若旧组已有 `trial_baselines` 记录但冻结目录被删（缓存丢失），`executeBranch` 与 `adopt` 都拒绝回退实时工作区。
- **迁移测试**：`LegacyDatabaseFixture.createV8`（`createV7` + `MIGRATION_7_8`）+ 原生 SQLite 在迁移前写入 v8 `trial_groups/branches/file_changes`（含一条旧 `DELETED` 与一条 `MODIFIED`）与预算池/卡片行 → `AppDatabase.build` 触发 v8→v9 迁移与 Room schema 校验，断言 `user_version=9`、旧行完整保留、新三表存在且对旧组为空、旧 `DELETED` 与旧 `MODIFIED` 的 `adopt` 均被拒写回且真实文件字节不变、结果卡可正常生成导出。

---

## 三、按老大规定顺序串行执行的测试、跳过项与 Lint（精确数字）

严格依次、串行调用（未并行构建不同包名，统一 `GRADLE_USER_HOME=D:\Android\DALEKO-work\.gradle-home`，`--offline`）：

1. `./gradlew.bat :app:testDebugUnitTest --offline`
   - **结果**：`BUILD SUCCESSFUL`，`exit=0`。
   - **JVM XML 统计**：**213 项测试，0 失败、0 错误、2 项跳过**（跳过项为原有条件跳过用例，本轮未新增跳过项；36 个测试类）。
   - 日志：`app/build/manual/overnight-2026-12-25/v7_1_fix/full-logs/1-testDebugUnitTest.log` 及最终复核 `1b-final-testDebugUnitTest.log`。
2. `./gradlew.bat :app:connectedDebugAndroidTest -PisolatedTest=true --offline`（隔离包 `com.example.dalyoko.validation`，Pixel 7 API 36 / Android 16 **x86_64 模拟器** `emulator-5554`）
   - **结果**：`BUILD SUCCESSFUL`，`exit=0`（运行前清空 `androidTest-results` 避免 `-P` 过滤缓存干扰）。
   - **隔离 XML 统计**：**136 项测试，0 失败、0 错误、0 跳过**。其中含 `TrialV71SafetyInstrumentedTest` 14 项、`DatabaseMigrationTest` 9 项（全类）、`V7AcceptanceInstrumentedTest` 4 项（全类）、`V6AcceptanceInstrumentedTest` 5 项（全类，含 1195 节点档案）。
   - 日志：`full-logs/2-connectedDebugAndroidTest.log`。
   - 诚实口径说明：全量 136 通过后，仅修改了 `TrialStudioScreen` 中「验证结果」下方一行尝试摘要的展示字符串（由截断英文改为中文短状态与 6 位 ID，不影响任何断言与业务逻辑）。修改后单独重跑了 `V7AcceptanceInstrumentedTest` **4/4 通过**、JVM **213 项通过**、`lintDebug` 与 `assembleDebug` 全过，交付的最终 APK 与本次本地提交源码完全一致（完整 136 全量对应的业务逻辑与 schema 与最终版完全相同）。
3. `./gradlew.bat :app:lintDebug :app:assembleDebug --offline`（不带 `-PisolatedTest`）
   - **结果**：`BUILD SUCCESSFUL`，`exit=0`。
   - **Lint XML 统计**：**0 Error，40 Warning，1 Hint**（与既有基线持平，V7.1 修复新增/修改代码 **0 Warning**，无新增设备权限）。
   - 日志：`full-logs/3-lintDebug-assembleDebug.log` 与最终复核 `3b-final-lint-assemble.log`。

---

## 四、Room v8→v9 迁移与正式包原地覆盖安装实测

- **归档 APK 路径**：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v7.1-fix-room9.apk`
- 包名：`com.example.dalyoko`（`aapt` 核对 `compileSdkVersion='37'`），构建不带 `-PisolatedTest`。
- **大小**：**24,044,891 字节**（约 **22.93 MiB**）
- **SHA-256**：`1abb998679f687a81a27321447c1da0c064d49d3495941d03cfbff1ff304e82e`
- **安装方式（覆盖升级，勿卸载）**：
  ```bat
  adb install -r D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v7.1-fix-room9.apk
  ```
- **模拟器原地升级实测**（在装有上一版正式包 Room v8、`user_version=8` 的模拟器上 `adb install -r`）：
  - 升级前：`user_version=8`，`conversations=26`，`messages=141`；
  - `Performing Streamed Install` → `Success`；
  - 启动后：Room 非破坏迁移 **`user_version=9`**，`conversations=26`、`messages=141` **完全不变**，旧数据零丢失；
  - 设备内实际安装的 `base.apk` SHA-256 与归档 APK 完全一致；`pm list packages` 仅有 `com.example.dalyoko`（无隔离包残留）；
  - 走查结束后再次核查：`user_version=9`，`conversations=26`，`messages=141`，`trial_groups=0`、`trial_adoptions=0`、`scheduled_tasks` 恢复原测试前数量（0），测试播种行和临时文件全部清理，`/sdcard/Download` 无遗留测试 PDF。
- **回退警告（Room 版本已升到 v9）**：安装了本包后数据库为 v9，**不能再直接 `adb install -r` 覆盖装回 V7.1/V7.0/V6（Room v8/v7/v6）旧 APK**（Room 禁止降级打开）。如需回退旧版，必须事先有数据库备份并走备份恢复，或在另一台未升级设备操作；切勿卸载清数据。AndroidManifest 与签名包名不变。

---

## 五、走查截图与自动核验 JSON（正式包，目录 `app/build/manual/overnight-2026-12-25/v7_1_fix/screenshots/`）

走查说明：为在**零付费模型调用**下验证正式包完整 UI 采用/撤销/结果卡链路，在隔离测试通过后向正式包注入了一个明确标注的走试做组（含合法 `trial_baselines` 冻结目录与清单、`trial_file_changes` 增量和 3 个带明确跳过原因的原件文件），**采用、撤销、生成 PDF 卡、SAF 另存弹窗均为在正式包真实 UI 上点击执行**并核对数据库与磁盘哈希；核验结束后**只清理本次播种的行和文件**（见上方清理后计数）。

| 截图文件 | 内容与验证点 |
|---|---|
| `01-overview-budget-stopped-amber.png` | 对比总览：共享预算上限 ¥3.00，分支 A `COMPLETED` 与分支 B `BUDGET_STOPPED`（B 部分成果摘要完整保留可见），回答行级 Diff、引用来源（共同前缀条数、来源对话跳转） |
| `02-verification-levels-and-attempts.png` | 验证结果列表：A 为绿色 `[通过]`，B 预算停止为琥珀 `[提示] B · 预算停止（不标记通过）`，跳过汇总为琥珀 `[提示] 跳过项 · 跳过验证汇总（3 项未纳入比较）`——**预算停止与跳过均不显示绿色通过** |
| `03-skip-reasons-and-segments.png` | 「文件差异与采用」页顶部**「跳过/未纳入比较项（3）」**卡片列出 3 条具体路径与原因（第 201 个上限、不可读权限拒绝、单文件超 4 MiB 上限），下方为文件 Diff 与按段勾选 |
| `04-after-adopt-active.png` | 在 UI 点「纯整文件」从 B 采用到分支 A 后：A 的内容已变为 B 的方案文本，`采用记录` 出现绿色 `已采用` 行与 `撤销采用` 按钮，数据库 `trial_adoptions` 为 `ACTIVE`（自动核验 `a_delta_matches_b_after_adopt`） |
| `05-after-undo-restored.png` | 在 UI 点「撤销采用」且稳定帧落定后：底行显示灰色 **`已撤销（逐字节恢复）`**、`撤销采用` 按钮消失，Diff 中 A 原来的「周四下班前」行恢复。数据库核验 `statuses_after_undo=["UNDONE"]`、`a_restored_to_original_A_segments=true`、3 个未复制跳过原件在工作区 SHA-256 全部未变 |
| `06-result-card-pdf-generated.png` | 点 `A·PDF` 生成结果卡：显示 `PDF · result-pdf-….pdf` 绿色 **`已生成`**、`PDF 格式检查通过（共 1 页）`，DB 三关为 `1/1/1`，下方五个动作（直接打开/预览/另存/分享/回到来源）齐全 |
| `07-saf-save-dialog.png` | 点「另存」打开真实系统 **SAF `Downloads` 保存文档界面**，底部预填文件名 `result-pdf-….pdf` 与 `SAVE` 按钮（截图后按返回取消，未向 Downloads 写垃圾文件） |
| `08-queue-draft-recovery-after-restart.png` | 走查第 3 项实测：`am force-stop` 杀进程后重新进入会话——持久化调度队列计数显示 `等待预算 1 · 结果待核对 1`；`[等待预算]` 项保留不自动重跑（按钮需手动点「确认执行」），中断 `RUNNING` 项由启动恢复核对转为 **`[结果待核对]`** 并注明「绝不自动重复执行未知操作」；底部输入框完整恢复草稿 **`V7.1 重启草稿保持测试文本 12345`**。自动核验 JSON 全部通过 |

自动核验 JSON 摘要（`screenshots/walkthrough-verify.json` 关键字段）：
- `statuses_after_undo = ["UNDONE"]`、`a_restored_to_original_A_segments = true`、`skipped_originals_present_and_hashed = true`；
- `result_card_db_row = "PDF|已生成|1|1|1"`；
- `restart_sched_budget_state = "WAITING_BUDGET"`、`restart_sched_running_recovered_to = "RESULT_REVIEW"`；
- `restart_draft_preserved_in_db = true`、`restart_draft_visible_in_input_ui = true`；
- **`restart_no_new_runs = true`、`restart_no_new_messages = true`、`restart_no_new_ledger_entries = true`**（重启重进没有重放未知操作、没有新增 run/消息/费用账本条目）；
- 清理后 `orig_draft_restored = true`、`scheduled_tasks_total_after_cleanup = 0`（与测试前一致）、`trial_groups_after_cleanup = 0`、`user_version_final = 9`。

---

## 六、老大第二节三条走查逐项说明（含 arm64 真机边界）

> 任务书原文：「真实 ARM64 手机可用时，使用独立测试包完成以下走查；没有真机就列为未测。」

- **arm64 真机状态**：代理环境只有 **x86_64 Android 模拟器**（`emulator-5554`），连不到用户的 arm64 物理手机，因此 **arm64 真机走查列为未测（未由代理执行）**。同时我们在隔离测试包（136 项全量）和 x86_64 模拟器上的正式包离线 UI 完成了对应的合成走查证据如下：
1. **1,195 节点、372 分支由 `1230` 切至 `1218`，核对固定约束和输入预览**：
   - **隔离测试包自动化已通过**：`V6AcceptanceInstrumentedTest.synthetic1195NodeArchiveBranchIsolationTenConstraintsAndCostTargets`（在本次 136 项全量中通过），断言恰好 1,195 节点、372 叶子分支，`1230` 与 `1218` 分支切换隔离、10 条固定约束（`P1..P10`）溯源与上下文预览成本缩减指标。另 `V6` 可编辑上下文预览测试同步通过。
   - **arm64 真机包走查**：未测（无真机）。
2. **A/B 修改同一份资料，按段采用、另存 PDF、撤销采用，核对文件字节和来源链接**：
   - **隔离测试包自动化已通过**：`V7AcceptanceInstrumentedTest`（按段采用、逐字节撤销、基准冲突、来源卡片、来源跳转回调）+ `TrialV71SafetyInstrumentedTest`（原件保护、跨组拒绝、外部改基准保护等）全部通过。
   - **x86_64 模拟器正式包 UI 实测**：见上方截图 `03`–`07` 与 JSON（采用生效、撤销逐字节恢复、3 个未复制原件 SHA 不变、PDF 卡绿「已生成」、SAF 另存弹窗打开后取消未写垃圾文件、来源会话链接在总览可跳转）。
   - **arm64 真机包走查**：未测（无真机）。
3. **审批等待、断网和预算耗尽时离开应用并重新进入，核对队列、草稿和账本，不重放未知操作**：
   - **隔离测试包自动化已通过**：`V6AcceptanceInstrumentedTest` 持久调度文件库重启测试（五状态恢复、`RUNNING` 未确认项转 `结果待核对`、绝不自动重跑扣费、手动停止落 `已中断` 不再扣费）与草稿跨进程/关库恢复测试在本次 136 全量中全部通过；`PersistentTaskScheduler` 重启恢复测试同样通过。
   - **x86_64 模拟器正式包 `force-stop` 重进实测**：见截图 `08` 与 JSON（`WAITING_BUDGET` 保持、`RUNNING` 恢复核对为 `RESULT_REVIEW`、草稿在 DB 与输入框均恢复、`agent_runs`/`messages`/`usage_ledger_entries` 三项计数前后完全不变——**零重放、零新增费用**）。
   - **说明与边界**：持久队列状态核对覆盖「预算耗尽等待/中断/重启」与持久草稿；内存中的工具确认弹窗在进程被杀后不会自动重放执行（重启核对机制与 `agent_runs` 计数核验一致）；**arm64 真机与真实断网（关 Wi-Fi/数据）下的物理真机走查未由代理执行**（本次离线测试无真实网络请求，不涉及真实断网账单）。

---

## 七、已知边界与范围声明

- **本轮只做 V7.1**：未实施第三节 V8（部分完成状态、`runId` 成果验收、`files_glob`/`files_grep`/`files_read_range` 新工具均保持未动）。
- **演示与试做模型调用**：正式包的「并行运行 A 与 B / 单跑 A / 单跑 B」若未开启离线演示，会用用户当前服务商真实发起模型请求（受共享预算与 4 文件工具白名单约束）；本次所有验证未触发真实付费模型调用。离线演示模式下试做分支会按本地演示脚本合成文本回复（离线演示不等于真实模型表现）。
- **未复制文件的取舍**：单目录超过 `WorkspaceFiles.list` 的 200 项列表上限时（`truncated=true`），超出部分无法通过现有 `list` API 翻页取出，会被明确记入跳过原因并整体跳过该目录未列出部分（不视为删除、原件不动）；如需覆盖超大单目录所有文件，需后续在 `WorkspaceFiles` 增加分页枚举（属于下一轮 V8/工具增强范畴，本轮未加新文件工具）。
- **Git 交付**：本地保留两个新提交（前置工作保存提交 `e8e6ac7` + 本轮独立 V7.1 修复提交），**未执行 `git push`**；是否上传 GitHub 由用户决定。构建产物、APK、复现日志与截图均按 `.gitignore` 保留在本机 `app/build/manual/...` 不纳入版本库。
