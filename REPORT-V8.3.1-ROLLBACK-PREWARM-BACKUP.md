# DALЁKO V8.3.1 第五轮评审修复与百万字全链路演练报告

日期：2026-12-28（北京时间）  
对应外部评审：第五轮 Code Review（Bug 54–61 + 第十一节产品命名与凭据提示精度 + 第十二节 T54–T61 专项验收测试 + 第十三节百万字级全链路演练建议）

## 一、交付结论与不变量

- **本轮一次性交付**：Bug **54–61 全部 8 项修复**（含 3 个 P0：Bug 54 读取失败误判已回滚、Bug 55 预热截断摘要被正式压缩复用、Bug 56 缺失附件仍宣称完整备份；4 个 P1：Bug 57 后台结束覆盖用户新切换分支、Bug 58 目标保存位置未回读校验、Bug 59 备份多表时间一致性、Bug 60 恢复后复用旧远程附件 ID；1 个 P2 范围/文案问题 Bug 61），以及第十一节命名/凭据提示修订、第十二节全部 **12 项 T54–T61 专项验收条件**、第十三节 **百万字级全链路合成演练**（实测通过并留存完整指标 JSON）。
- **Room 版本保持 v11 不变**：本轮仅调整既有 DAO `@Query` SQL（`markRolledBackForPath` 限定只把 `COMMITTED/ROLLED_BACK` 标为已回滚；新增 `updateLeafIfCurrent` 条件更新查询）与业务代码，**零 `@Entity` 字段/表结构变更、零新增 Migration、零破坏性回退**。
- **零新增权限、零新增 Gradle 依赖**：`app/src/main/AndroidManifest.xml` 与 `app/build.gradle.kts` `git diff` 均为空。
- **正式包与正式库未由代理改动**：代理全程未安装、未卸载、未启动、未写入正式包 `com.example.dalyoko`。模拟器正式包仍是此前用户自己使用的旧版（Room v10），正式库经规范 WAL 副本核验保持 **`user_version=10`、26 会话、141 消息**（`devkit.py db` 读 `.db`/`.db-wal`/`.db-shm` 同名配对），与基线一致。
- **APK 约定遵守**：本轮为日常 debug 更新，按既定规则**默认未打包归档新 APK、未安装正式包**。此前归档与 Release 的 `DALYOKO-v8.3-room11.apk`（GitHub Release `v8.3-room11`）是 **V8.3** 构建，**不包含本轮 V8.3.1 修复**；需要 V8.3.1 安装包时请明确说「打包」。

## 二、Bug 54–61 根因、修复与测试对照表

| Bug | 优先级 | 根因（V8.3 代码复核确认） | V8.3.1 修复方案（主要文件） | 验收测试 |
|---|---|---|---|---|
| 54 读取失败被误判为已回滚 | 🔴 P0 | `readBytesIfExists` 抛异常（用户把新建文件扩到 >4 MiB、路径变成目录、I/O 错误）时 `currentBytes == null`，`alreadyAtTarget` 未以 `readable` 为前置且判断块排在 `pathOps/imageProblem/hasUnresolved` 之前，导致「读取失败 == 文件不存在」并提前 `markRolledBack` 与 `markRolledBackForPath`（连带把 `PENDING_REVIEW` 改成 `ROLLED_BACK`） | `FileSnapshotRollback.kt`：`alreadyAtTarget = readable && ...`；严格按 `!readable → pathOps.isEmpty → imageProblem → hasUnresolved → committedOps.isEmpty → alreadyAtTarget(幂等确认) → expectedFinalHash/currentHash` 优先级 `when` 分流；`Daos.kt` `markRolledBackForPath` SQL 增加 `AND commitState IN ('COMMITTED','ROLLED_BACK')` 双保险 | `t54_1`（新建/已存文件被用户扩到 5 MiB 报告冲突、0 删除、`rolledBackAt` 为 null、文件原样保留）；`t54_2`（变目录不标记已回滚且目录与用户文件保留、`PENDING_REVIEW` 且文件已不在也绝不静默标已回滚、已提交新建文件真被删除可幂等确认） |
| 55 预热摘要仍首尾截断且被正式压缩直接复用 | 🔴 P0 | `maybeStartPrewarm` 仍调 `buildTranscript`（120k 首尾截断 + 单条 16k 剪枝），`compactContext` 只看 `prewarmDoneKey == cacheKey` 就直接复用，绕过 `buildFullCoverageChunks` + `summarizeLayers`；演示正式压缩路径也仍调 `buildTranscript` | `ChatViewModel.kt` + `ContextCompactor.kt`：自动预热先算 `buildFullCoverageChunks(branchPath)`，**`size > 1` 直接跳过自动全局预热**（不发起后台截断请求也不发起数十次付费调用）并清掉旧缓存；单分片预热输入用完整 `fullChunks.first()`，产出携带 `PrewarmedSummary(text, coveredMessageIds, sourceHash, strategyVersion, completeCoverage)` 元数据；正式压缩仅当 `canReusePrewarmedSummary`（完整覆盖 + 策略版本一致 + 覆盖消息 ID 全等 + 源哈希一致 + 文本非空）且关注点为空且 key 匹配时才复用；演示正式压缩单分片完整输入（与旧短对话提示逐字一致）、多分片本地分层摘要（0 模型调用） | `t55_1`（30 万字符 3 哨兵合成对话开启预热后做无关注点压缩：模型输入覆盖首/中/尾 3 哨兵、无任何首尾省略标记、分片要点调用 ≥2 次、检查点摘要含中段哨兵）；`t55_2`（纯策略矩阵 + VM 正反对照：完整预热缓存可复用，`completeCoverage=false`/哈希过期/版本漂移缓存被忽略并重新调用模型）；`t55_3`（单分片短路径预热仍 1 次调用且写入 `completeCoverage=true` 元数据） |
| 56 缺失附件的备份仍显示完整 | 🔴 P0 | `exportBackup` 对缺失文件只写 `attachmentBlobs[attId]=null`；`verifyBackup` 对 null 直接跳过；UI 固定写「已导出并二次校验完整备份……含全部分支与附件」 | 引入 `AttachmentCoverage(totalRecords, includedFiles, missingLocalFiles, remoteOnlyFiles, unreadableFiles)`、`BackupStatus{COMPLETE, PARTIAL, INVALID, UNVERIFIED}`、`MissingAttachmentInfo`（三类：`MISSING_LOCAL`/`UNREADABLE`/`REMOTE_ONLY`）与统一文案函数 `formatAttachmentCoverageSummary`（如「已备份 N 个会话、M 条消息和 97/100 个附件。另有 3 个附件缺失，备份仅保留其历史记录（部分备份 PARTIAL）。」）。manifest 记录覆盖与清单，verify 从表行+`attachmentBlobs` 实际映射**独立重算覆盖**并交叉核对 manifest（声称 COMPLETE 实际有缺失直接判 `INVALID` 且 `ok=false`）；UI 导出/导入均显示 COMPLETE/PARTIAL 与覆盖数，并提供「查看未打包/远程附件清单」折叠列表 | `t56_1`（100 附件缺 3 → `PARTIAL`、`includedFiles=97`、`missingLocalFiles=3`、缺失清单恰为 3 个缺失 ID、文案含 `97/100` 与 `3 个附件缺失`、恢复后 97 字节文件 + 3 条 `localPath=null` 历史记录）；`t56_2`（remote-only 单独计 `remoteOnlyFiles=1` 并标 `REMOTE_ONLY` 类别，状态 `PARTIAL`） |
| 57 后台任务结束覆盖用户中途切换的分支 | 🟠 P1 | `preserveBrowserLeaf` 执行期助手/工具/插话/流式增量落库仍走 `repo.appendMessage`（内部 `updateLeaf` 把 `currentLeafId` 一路推到后台新消息上），`finally` 又**无条件** `updateLeaf(id, browserLeafBefore)` 拉回任务开始前节点；用户中途从 B 切到 C 会被执行期和结束阶段两次覆盖 | `TaskCoordinator.kt` 新增局部 `persistRunMessage`：当 `preserveBrowserLeaf=true` 时直接 `db.messageDao().insert(row)` 沿 `parent` 链写消息，**全程绝不移动 `currentLeafId`**；`finally` 改为在 `NonCancellable` 事务内仅当当前 `currentLeafId` 仍属于本后台任务写入的节点集合 `backgroundWrittenIds` 时才通过 `updateLeafIfCurrent`（SQL `WHERE currentLeafId = :expected`）条件恢复到 `browserLeafBefore`，否则完全不动 | `t57_1`（模型首请求阻塞期间用户在 B→C 切分支，任务结束后仍停在 C 且后台消息已持久化）；`t57_2`（流式输出全过程高频采样 `currentLeafId` 始终等于 B，从不跳到后台节点）；`t57_3` 守卫（普通前台 `preserveBrowserLeaf=false` 运行仍正常推进 `currentLeafId` 到助手回复） |
| 58 备份最终保存位置未回读校验 | 🟠 P1 | 引擎只自校验 cache 临时文件，UI 流拷贝到 SAF `uri` 后直接显示成功，USB/云盘/配额不足等静默截断无法发现 | `DalyokoBackupEngine` 新增 `writeAndVerifyToDestination(tmp, openOutput, openInput)`：写前算临时文件 SHA-256/长度 → 流式 64 KiB 写入目标并关闭 → 流式回读目标重算长度与 SHA-256 比对；`openInput` 返回 null 或抛异常时返回 `ok=true, verifiedAtDestination=false` 并明确提示「目标存储位置尚未完成回读验证」；不一致返回 `ok=false`；`exportBackup` 自身本地原子替换后也回读最终文件比对临时文件哈希。UI 使用该方法并据三态分别提示「已回读校验一致」「尚未完成回读验证」「最终保存位置校验未通过，请不要据此删除原设备数据」 | `t58_1`（正对照通过；`FilterOutputStream.close()` 静默截断到 2/3 长度的目标回读必判 `ok=false` 且原因含「回读」；`openInput=null` 与抛 `SecurityException` 两种不可回读均 `ok=true` 但 `verifiedAtDestination=false` 且提示含「回读」「未」） |
| 59 备份不同表来自不同时间点 | 🟠 P1 | `conversations → messages → attachments → context_pins → context_references` 逐表无事务查询，后台任务可在表间插入消息+附件，产生附件在、依附消息不在的跨表撕裂 | `exportBackup` 把所有表的 `SELECT`（含新增 `context_checkpoints`）放进**单一 `db.withTransaction` 一致性快照**（事务内非挂起游标查询，避免嵌套 `withContext` 丢事务上下文）；事务提交后才执行 `afterSnapshotReadHook`、附件磁盘稳定副本复制（复制前后 `length` 与复制字节数三方相等才接受，期间被改判 `UNREADABLE`）与压缩哈希；`verifyBackup` 补齐关系一致性校验（所有消息 `conversationId` 在会话表、`currentLeafId` 非空须指向同会话消息、**孤立附件**（`messageId` 不存在或跨会话、附件会话不存在）直接拒绝、固定事实来源引用、引用 `targetId`/`branchLeafId` 存在性、检查点 `rootMessageId` 存在性） | `t59_1`（确定性并发注入：测试钩子在表快照读取后触发独立线程事务写入新消息 `m-late`+新附件 `att-late`；导出 ZIP 内附件 `messageId` 必须全在导出 `messages` 集合、`currentLeafId` 有效、`att-late` 与 `m-late` 同进同不出，且源库事后确实已写入这对新行证明并发写真实发生）；`t59_2`（重算 `checksums.json` 使 SHA 完全合法的篡改包：孤立附件 `messageId`、悬空 `currentLeafId`、悬空 MESSAGE 引用 targetId 全部 `verify.ok=false` 且 `status=INVALID`，恢复 `ok=false` 且目标库零写入） |
| 60 新设备恢复后复用旧远程附件 ID | 🟠 P1 | 恢复附件只重映射 `id/conversationId/messageId/localPath`，保留 `remoteFileId`；`toRequestMessages` 非图片文档直接 `attachment.remoteFileId ?: upload(...)`，换服务商账号或远程文件过期时会拿旧 ID 发给新账号 | ① 恢复附件一律写入 `"remoteFileId" to null`（两种模式均清除，下次使用时按当前服务商重新上传）；② `TurnPlan.toRequestMessages(canReuseRemoteFileId = ..., upload = ...)`（`upload` 保持最后参数兼容所有尾随 lambda 调用）：非图片文档仅在 `canReuseRemoteFileId(attachment)` 为真时复用 `remoteFileId`，否则用本地文件调用 `upload`；支持仅有有效远程 ID 的文档复用路径（若 `remoteFileId` 被复用且本地文件缺失时也可走远程 ID，图片始终要求本地字节 base64）；③ `TaskCoordinator` 上传回调写入新 `RemoteFileScopeRegistry`（SharedPreferences `remote_file_scope` 仅存 `SHA-256(profileId + "|" + key)` 范围指纹，**绝不存明文 Key**），仅当 `profileId` 与当前 API Key 指纹均匹配上传时记录才允许复用 `remoteFileId`，跨服务商/跨账号/无记录一律重新上传 | `t60_1`（两种模式恢复后 `remoteFileId == null` 且本地文件哈希一致；`toRequestMessages` 调用 `upload` 生成新账号远程 ID 且请求 blocks 不含旧 ID；显式传入过期 `remoteFileId` + `canReuseRemoteFileId={false}` 也强制 `upload`；`RemoteFileScopeRegistry` 同账号同 Key 可复用、同服务商不同 Key 不可复用、跨服务商不可复用、未记录默认不可复用） |
| 61 完整备份范围与命名/凭据提示不精确 | 🟡 P2 | UI 标题「.dalyoko 完整备份与恢复」易被理解为整机全量应用数据备份；检查点独立元数据表 `context_checkpoints` 未纳入；「绝不导出 API Key」未提示用户手贴在正文/附件里的密钥会随原文导出 | UI 标题改为 **「.dalyoko 聊天记录完整备份与恢复」**，设置页按钮改为 **「聊天记录完整备份与恢复（.dalyoko）」**，README/FEATURES 同步改称「聊天记录完整备份」；正文明确列出**范围边界**（不含工作区全部文件、费用账本、任务调度记录、分段摘要缓存等，不等同整机全量应用数据迁移）与精确凭据提示（保留「绝不导出 API Key」同时写明「**不读取应用凭据库。聊天正文及附件将按原内容导出，若你曾把密钥粘贴在聊天正文或附件中，仍可能随内容导出，请妥善保管备份文件**」）。在声明支持的范围内补齐 **`context_checkpoints`（检查点独立元数据）**：导出进 `tables/context_checkpoints.json`、独立副本模式全量重映射 `id`、`conversationId`、`rootMessageId`、`sourceLeafId`、`selectedAttachmentIdsJson` 内附件 ID 与 `summaryItemsJson` 内 `sourceMessageIds`；verify 对该表设为**可选校验项**，因此 **V8.3 旧版 `.dalyoko` 备份（无此条目）仍能通过校验与恢复**，向后兼容 | `t61_1`（MERGE 到空库原 ID/关系全保留；INDEPENDENT_COPY 到另一空库经 ID 映射验证消息父子、`currentLeafId`、检查点 `rootMessageId`/`sourceLeafId`/`selectedAttachmentIdsJson`/`summaryItemsJson.sourceMessageIds`、引用 `MESSAGE`/`ATTACHMENT` targetId 与 `branchLeafId`、pin 来源消息与分支叶全部重建一致，附件哈希一致且 `remoteFileId` 已清空）；`BackupRestoreDialogInstrumentedTest` Compose 文案断言更新并通过 |

## 三、第十一节范围说明（诚实边界）

当前 `.dalyoko` 已覆盖 **7 张表条目**（5 张必需表：`conversations`、`messages`、`attachments`、`context_pins`、`context_references`；1 张向后兼容可选表：`context_checkpoints`）及本地可读附件原始字节（内容寻址去重 `blobs/<sha256>.bin`）。

**明确不包含**：`segment_summaries` 分段摘要缓存（可重算）、`persistent_drafts` 未发送草稿、`agent_runs`/`run_steps`/`approvals` 运行与审批历史、`file_snapshots`/`file_operations` 文件写前快照与操作记录、`usage_ledger_entries` 费用账本、`scheduled_tasks`/`queued_sends` 调度与队列、`trial_*` 试做快照、`run_acceptance_*` 验收条件、工作区全部文件。也不读取 SharedPreferences/Keystore/`ApiKeyStore`。所有这些都已在 UI 文案和本节写清，不再以「全量应用数据备份」宣传。

## 四、TDD 先红后绿证据（全部离线、合成数据）

证据目录：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\v831-2026-12-28\`（gitignored，本机留档）。

1. **测试先行**：先写全部专项测试文件，只在主代码加入类型/默认参数桩（不改变被测旧逻辑行为，仅让测试可编译）：
   - 兼容桩包括：`PrewarmedSummary`/`canReusePrewarmedSummary`（桩返回 `entry != null` 不做覆盖校验）、`ChatViewModel.prewarmedEntry` 字段（桩阶段不参与逻辑）、`AttachmentCoverage`/`BackupStatus`/`MissingAttachmentInfo`/`DestinationWriteResult` 数据类与格式化纯函数、`ExportResult`/`BackupVerification` 带默认值尾部字段、`exportBackup` 可选 `afterSnapshotReadHook`、`writeAndVerifyToDestination`（桩只写不回读并返回成功）、`toRequestMessages` 的 `canReuseRemoteFileId` 默认参数（桩忽略）、`RemoteFileScopeRegistry`（桩恒可复用）、`ConversationDao.updateLeafIfCurrent`（纯新增 DAO 方法，旧 `TaskCoordinator` 未调用）。
2. **修复前 RED 实测**（日志 `v831-jvm-red.log`、`v831-inst-red.log`、`v831-inst-red-summary.json`）：
   - JVM `V84PureLogicJvmTest`：**4 项运行，1 项失败（目标 `prewarmReusePolicyMatrixRejectsPartialHashMismatchAndVersionDrift` 红在 `AssertionError`），0 错误**，另 3 项纯函数/文案守卫通过。
   - 设备 4 个测试类：**16 项启动、15 项失败，`nonAssertionFailures: []`（15 项全部为 `AssertionError`/`ComparisonFailure`，0 崩溃/异常错误）**；唯一先通过的是刻意设计的守卫 `t57_3_guardForegroundNormalRunStillAdvancesLeafNormally`。典型红灯消息：
     - Bug 54：`读取失败/超限必须报告冲突而非静默成功 expected:<1> but was:<0>`；`变成目录的路径绝不能标记已回滚 expected null, but was:<1798473034478>`（直接把新建目录路径标成了已回滚！）
     - Bug 57：`用户中途主动切到分支 C 后，后台任务结束绝不得把浏览叶拉回 B expected:<m-t57-[c]> but was:<m-t57-[b]>`；流式期间采样 `currentLeafId` 全部变成后台新消息 UUID 而非浏览叶 B。
     - Bug 55：`MIDDLE_SENTINEL_002 中段哨兵必须进入模型输入（实际输入次数=2，总输入字数=240425）`（预热截断输入导致中段哨兵完全没进模型）；`completeCoverage=false 的不完整预热结果不得直接成为最终摘要`。
     - Bug 59：`导出内附件 att-late 的所属消息 m-late 不在导出消息集合内（跨表时间点不一致）`（并发写入确实在表间落库并撕裂备份）；`孤立附件即使 checksums.json 哈希重算匹配也绝不能通过校验`。
     - Bug 56/58/60/61 与 UI 标题断言也均红在对应业务断言上。
   - 合计 **16 个目标测试方法修复前红灯**（JVM 1 + 设备 15），与 4 个先通过守卫区分清楚。
3. **诚实补充说明（测试微调记录）**：
   - 首轮 RED 中有 2 个测试夹具问题（`setContextWindowTokens(1_000)` 非合法档位抛参数异常、`seedLongConversation` 先插消息再插会话撞 `messages.conversationId` 外键），修正夹具（合法 `32_000` 档位配 `30_000` tokens；先插会话行再插消息）后**重新跑了完整 16 项 RED 批次**，上面 15 红 1 守卫的数据即来自修正后干净批次。
   - `t60_1` 在首轮 GREEN 时发现夹具把附件挂在助手消息 `leaf60` 上，而产品 `TurnPlan.selectedFiles` 只收集用户消息附件（合理产品契约）；把测试附件改为挂在用户消息 `u-c60` 后重跑通过。该测试修复前 RED 在第 446 行 `assertNull(row.remoteFileId)` 已触发，RED 证据本身真实有效。
   - `t61_1` 修复前 RED 停在前置的附件覆盖数断言（桩默认 0），修复后完整执行了后续全部检查点元数据、ID 映射引用/固定事实/附件重建断言并全绿。
   - `t59_1` 使用与 V8.3 Bug 38 `onAfterFilePersistedHook` 同类的显式故障窗口注入钩子：桩阶段钩子位于 `messages` 与 `attachments` 两次无事务读取之间（复现表间并发写撕裂窗口）；修复后钩子位于整个 `db.withTransaction` 快照事务提交之后，因此既验证旧路径确实撕裂，也验证新事务关闭撕裂窗口后导出快照自洽。
4. **修复后定向 GREEN**：JVM 定向 `V84PureLogicJvmTest` + `V83ContextIntegrityJvmTest` **12/12 全绿**；设备批次 1（新增 16 项 + 既有备份 `DalyokoBackupInstrumentedTest`、预热 `SubagentAndPrewarmInstrumentedTest` 共 24 项）修完 `t60_1` 夹具后全绿；设备批次 2 回归（`V84BackupIntegrityInstrumentedTest`、`V83RollbackContextAuditInstrumentedTest`、`V83CompactEndToEndInstrumentedTest`、`FileRollbackInstrumentedTest`、`ReliableFileUndoInstrumentedTest`、`SimilarPatternIntegrityInstrumentedTest`、`V82FaultInjectionInstrumentedTest`、`V81AcceptanceAndSearchIntegrationTest`）**61/61 全绿 0 失败**（日志 `v831-inst-green-batch1.log`、`v831-inst-regression-batch2.log`）。

## 五、第十三节百万字级全链路合成演练（已正式完成，含实测指标）

测试类：`app/src/androidTest/java/com/example/dalyoko/harness/V84MillionCharStressDrillInstrumentedTest.kt`（`V84MillionCharStressDrillInstrumentedTest#millionCharFullChainSyntheticDrill`，已纳入 263 项隔离设备全量并再次通过）。  
原始指标归档：`million-char-e2e-metrics.json`，仪器日志：`million-char-e2e-inst.log`（JUnit 报告 `Time: 13.515` 秒）。

### 5.1 合成数据规模（全部本地生成，零真实聊天/零真实密钥）

| 参数 | 评审建议规模 | 本轮实测规模 |
|---|---:|---:|
| 中文正文总字数（初始 5,000 条 `content.length` 之和） | 1,100,000 | **1,100,000（精确相等断言）** |
| 初始消息总数 | 5,000 | **5,000（精确相等断言）** |
| 主分支（主脊 1,500 轮 = 3,000 条消息） | 1 | **1** |
| 子分支 | 50–100 | **80 个子分支**（每个 22 条消息） |
| 历史编辑节点 | 200 | **200**（`sourceMessageId` 关联原节点） |
| 图片附件（Canvas 合成真实 PNG） | 100 | **100**（互不相同的颜色内容） |
| 文档附件（合成文本） | 30 | **30** |
| 固定事实（`context_pins`） | 50 | **50** |
| 手动引用（`context_references`） | 100 | **100**（70 条 MESSAGE + 30 条 ATTACHMENT） |
| 重要剧情哨兵（`PLOT_SENTINEL_0001..0200`） | 200 | **200**（均匀植入主脊，编辑后活动分支全部覆盖） |
| 检查点（独立元数据 `context_checkpoints` + 检查点消息对） | 20 | **20** |

### 5.2 全链路步骤与核验结果

流程完整执行：构造并导入新库 → 固定种子随机抽取 31 个分支重建路径 → 在主链最后一条用户提问上做**编辑与重新生成**（离线 Fake Provider，原分支节点保留、新分支生成助手回复并推进当前叶）→ **正式压缩上下文**（开启预热开关，验证多分片自动预热跳过、连续分片+分层合并覆盖全部分支哨兵且 `<recent-context>` 保留最近完整轮助手回答）→ **导出 `.dalyoko` 备份** → **恢复到两个全新数据库**（`INDEPENDENT_COPY` 全新 ID 与 `MERGE_ORIGINAL_IDS` 原 ID）→ **逐条哈希/父子/分支可达/附件/引用/检查点核验** → **8 维度深度数据自检** → **在恢复后的数据库上再次发送消息**（离线 Fake Provider）。

关键说明：
- 编辑重生成与恢复后再发送属于用户单次模型请求，受产品既有 `TurnPlan.tooLarge`（单次上下文预算 800,000 字符）保护，因此测试按产品实际可用方式使用 `historyLimit = 80` 限定单次请求窗口；而 **`/compact` 压缩走完整分支 `branchPath`（实测 1,034,364 字符）经 `buildFullCoverageChunks` 全量分片**，没有任何 800k/120k 截断。
- 摘要覆盖率度量诚实区分：
  - `contextSummaryInputSentinelCoverage = 1.0`：统计 **200 个剧情哨兵实际出现在传给模型的分片摘要输入中的比例**，这是纯输入覆盖指标，结果 **200/200 = 100%**（共 10 次摘要模型调用 = 9 个连续分片要点 + 1 次最终合并）。
  - `contextFinalSummarySentinelRetention = 1.0`：离线 Fake Provider 会把它在输入里看到的哨兵 token 原样回显到片段要点与合并摘要中，用于验证**分片→合并→写入检查点消息**整条管道不丢 token（检查点摘要段确实包含全部 200 个哨兵）。**这不代表真实大模型摘要的语义保留率**——真实付费模型表现本轮未测（离线边界）。

### 5.3 实测指标表（x86_64 模拟器 Pixel 7 API 36，2 GB RAM / 2 核，测试期间宿主机可用内存约 4,616 MB）

| 指标 | 实测值 |
|---|---:|
| 导入耗时 `importMs`（5,000 消息 + 130 附件 + 50 固定事实 + 100 引用 + 20 检查点元数据，分块事务写入） | **769 ms** |
| 31 个随机分支重建耗时 `branchRebuildMs` | **158 ms** |
| 编辑与重新生成耗时 `editRegenMs`（含 1 次 Fake 模型往返与落库） | **181 ms** |
| 压缩前活动分支消息数 / 正文字数 | **3,000 条 / 1,034,364 字** |
| 自动预热窗口内模型调用次数（1.2 s 窗口，预热开关开启） | **0 次（多分片跳过全局预热生效）** |
| 压缩耗时 `compactMs`（含全量分片与分层合并） | **448 ms** |
| 分片摘要模型调用数 `summaryPartModelCallCount` | **10** |
| 上下文摘要模型输入哨兵覆盖率 | **1.0（100%，200/200）** |
| 最终检查点摘要哨兵保留率（Fake 回显管道度量） | **1.0（100%，200/200）** |
| 备份导出耗时 `exportMs`（含一致性事务快照、暂存副本、自校验与落盘后回读哈希） | **1,020 ms** |
| 导出 `.dalyoko` 文件大小 | **165,075 字节**（重复填充文本压缩率高；原始 JSON 数 MB） |
| 独立副本恢复耗时 `restoreCopyMs`（`INDEPENDENT_COPY`，含解压暂存 blob、ID 重映射与事务写入） | **2,160 ms** |
| 合并原 ID 恢复耗时 `restoreMergeMs`（`MERGE_ORIGINAL_IDS`） | **1,544 ms** |
| 恢复消息数（独立副本 / 合并） | **5,004 / 5,004**（源库导出前 5,000 + 编辑重生成 2 + 压缩检查点 2 = 5,004，完全一致） |
| 逐条消息正文 SHA-256 一致数 | **5,004 / 5,004** |
| 父子关系经 ID 映射一致数 | **5,004 / 5,004** |
| 分支父子链逐节点同构可达核验数 | **102 条分支全部通过**（80 子分支 + 20 随机编辑分支 + 压缩前主分支长链 + 当前检查点叶；长主分支恢复后重建字数精确等于 1,034,364） |
| 附件内容 SHA-256 一致数 | **130 / 130**（全部 `remoteFileId` 已清空，`messageId` 映射正确） |
| 固定事实 / 引用 / 检查点独立元数据重建 | **50 / 50、100 / 100、20 / 20** 全部经映射核验一致 |
| 逐条与图结构核验总耗时 `verifyAllMs` | **3,785 ms** |
| 深度自检耗时 `deepAuditMs` 与结果 | **53 ms**；**8 个维度全部 `PASS(0)`**，`hasIssues = false`，一致性读事务 = true |
| 恢复后再次发送耗时与结果 | **76 ms**，运行 `COMPLETED`，模型输入包含恢复的检查点摘要与新提问，助手回复落库 |
| 测试主体总耗时 `totalMs`（JUnit 方法计时） | **13,387 ms**（仪器报告 `Time: 13.515` 秒） |
| 峰值 Java 堆占用 `peakJavaHeapMb`（进程上限 `maxHeapMbLimit = 192 MB`） | **58.77 MB**（仅占堆上限约 30.6%） |
| 峰值进程 PSS `peakPssMb`（后台每 120 ms 采样 `Debug.getPss()`） | **237.82 MB** |

演练完成后测试在 `finally` 内自动关闭并删除 3 个临时数据库、源附件目录、备份输出目录、本次新增的恢复附件文件，并复位 DataStore 演示/预热/窗口档位设置；指标文件由宿主机拉回归档后从设备侧删除。

## 六、干净全量验收结果（最终源码，串行执行）

全部命令离线（`--offline`）执行，JVM → Lint → 隔离设备全量严格串行，绝不并发跑两个 Gradle 构建：

| 项目 | 结果 | 耗时 / 细节 |
|---|---|---|
| 干净 JVM 单元测试（`:app:testDebugUnitTest`，正式配置，先删旧 XML） | **252 项（46 个测试类），0 失败、0 错误、2 项既有条件跳过**，`exit=0` | 35.3 s（`clean-jvm.log`） |
| 干净 Lint（`:app:lintDebug`，正式配置） | **0 Error，40 Warning，1 Hint**，与既有精确基线完全一致、零新增警告，`exit=0` | 65.1 s（`clean-lint.log`） |
| 干净隔离包设备仪器全量（`:app:connectedDebugAndroidTest -PisolatedTest=true`，Pixel 7 API 36 x86_64，2 GB RAM / 2 核） | **263 项全部通过（0 失败、0 错误、0 跳过，51 个测试类），`exit=0`** | 271.5 s（`clean-inst.log`） |
| 迁移专项 | `DatabaseMigrationTest` **10/10** + `MigrationMatrixInstrumentedTest` **5/5** = **15/15** 全部通过 | 含在干净设备全量 XML 统计内 |
| 配置与数据库 | Room **v11** 不变；`AndroidManifest.xml` 与 `app/build.gradle.kts` 零 diff；正式包未动，正式库规范 WAL 核验仍 `user_version=10`、26 会话、141 消息 | 见本节说明 |

测试数量对账：
- JVM：V8.3 的 248 + 新增 `V84PureLogicJvmTest` 4 项 = **252**。
- 隔离设备：V8.3 的 247 + 新增 `V84RollbackAndLeafInstrumentedTest` 5 项 + `V84PrewarmCoverageInstrumentedTest` 3 项 + `V84BackupIntegrityInstrumentedTest` 7 项 + `V84MillionCharStressDrillInstrumentedTest` 1 项（=16 项）= **263**；另有既有 `BackupRestoreDialogInstrumentedTest` 1 项更新了标题与凭据说明断言（不计入净增数）。247 + 16 = 263，与 XML 统计精确吻合。

## 七、宿主机内存与进程收尾记录

- 本轮开发中曾因模拟器（2 GB）与空闲 Gradle 守护进程同时驻留，观测到宿主机可用内存短时降到约 **1,358 MB**。处置方式：立即通过官方 `gradlew.bat --stop` 停掉自己的空闲守护进程（可用内存恢复到约 **3.0 GB**），并在跑百万字压测前采用「Gradle 构建安装完 → `gradlew --stop` 停守护进程 → 纯 `am instrument` 压测」方式运行，压测前宿主机可用内存达 **4,616 MB**。
- 最终收尾：确认正式 App `pidof` 为空后执行 `adb emu kill` 正常关闭模拟器（未用 `-wipe-data`，正式包从未动过），确认 `.validation` 与 `.validation.test` 均不在 `pm list packages` 中（列表只剩 `package:com.example.dalyoko`），执行 `gradlew.bat --stop` 停止全部自有 Gradle 守护进程。
- 收尾后测量：宿主机 `FreePhysicalMemory` **7,189,164 KB（约 7,021 MB ≈ 6.86 GiB）**，性能计数器可用内存 **7,219 MB（约 7.05 GiB）**，空闲虚拟内存 `FreeVirtualMemory` 21,178,116 KB（约 20.2 GiB）。记录于 `final-memory-cleanup-v831.json`。
- 全程**未关闭/结束任何用户桌面应用**（Edge、QQ、微信、Qoder 等均未动），**未修改注册表启动项、页面文件、电源或防火墙等任何系统设置**，**未重启或关机**。

## 八、边界与未做事项（如实说明）

- 全程离线：测试仅使用合成数据、本地脚本化 Fake Provider、离线演示路径或 JVM `MockWebServer`，**未调用任何真实付费 API**，未读取、打印或导出任何真实 API Key；API Key 仍只能由用户在应用内自行输入。
- 设备测试均在 **x86_64 模拟器**（Pixel 7 API 36，Android 16）完成，**arm64 物理真机未由代理测试**。
- 评审第十一节中更细粒度的未来备份分类（独立的工作区备份、完整应用数据备份、跨服务商远程附件归属字段落库等）属于产品路线图扩展，本轮在「聊天记录完整备份与恢复」明确定位内把声明支持的关系与检查点元数据做完整，并用 `RemoteFileScopeRegistry` 在不动数据库结构的前提下实现了远程 ID 的服务商+账号 Key 范围绑定。分段摘要缓存 `segment_summaries` 刻意不纳入备份（属于派生缓存，可由消息原文按当前策略版本重建，恢复后也会自然按需重算）。
- 老大暂缓项继续保持未做：Linux 捆绑、跨应用控屏、插件市场、多代理扩张；真实 DSH `SessionBackend` 接入与付费对照评测仍需 arm64 真机与用户单独明确授权。
