# DALYOKO V8.3 文件恢复、长对话上下文、数据自检与完整备份专项报告

- 日期：2026-12-28（北京时间）
- 基线：本地代码在 **V8.2（`86e01f8`，已在 GitHub `main`）** 之上实施。注意：第四轮外部评审附件开头写明评审对象是 GitHub 当时的 V8.1（`6a89d32`），因此附件中 Bug 23–33（评审明确不重复讨论）以及评审第六节的 Bug 23/24「今晚优先五件」前四件中的 23/24、以及 **Bug 42（演示摘要污染真实缓存）** 均已在 **V8.2 中先行修复**；本轮在 V8.2 基础上补齐第四轮 **Bug 34–53** 中剩余全部 **19 项新问题**，并为已在 V8.2 修好的 Bug 42 补防回归测试、为 Bug 43 补摘要策略版本与来源类型键隔离。
- 版本落地范围：一次性合并落地了评审第六节规划表中的 **V8.3（Bug 34–40 文件恢复可靠性）+ V8.4（Bug 41–49 长对话与上下文完整性）+ V8.5（Bug 50–53 数据自检）**，以及评审第五节中**明确建议优先做的「可迁移的完整备份（.dalyoko）」**、**「数据库升级测试矩阵」**与**「故障注入与状态机测试」**。评审标注为 V9.0 长期产品路线图的部分建议（见第八节边界说明）未冒充已完成。
- **Room 数据库：由 v10 非破坏升级至 v11**（`MIGRATION_10_11`）。本轮因 Bug 37 要求持久化创建快照时的 `originalSha256`/`originalSizeBytes`、Bug 52 要求用原始哈希而非「自算自验」校验快照字节而必须加两列。迁移只做 `ALTER TABLE file_snapshots ADD COLUMN`（可空列）与按主键 keyset 分页（每页 50 行，低内存）回填，回填时**优先交叉核对首条 `file_operations.preHash`**，绝不删表、绝不 `fallbackToDestructiveMigration`。升级后设备**不可直接降级覆盖装回 Room v10 或更早旧包**。
- **权限与依赖**：未改 `AndroidManifest.xml`、未改 `app/build.gradle.kts`，**零新增权限、零新增 Gradle 依赖**（ZIP 用 JDK `java.util.zip`，备份行 JSON 用 Android 自带 `org.json`/`JsonWriter`，序列化沿用已有 `kotlinx.serialization`，SAF 文件选择通过用户授予的临时 URI 访问、无需存储权限）。
- **APK 与装机约定（按用户既定规则）**：本轮**不导出/不归档新 APK，也不 `adb install -r` 安装正式包**。模拟器上的正式包仍是此前留档的旧 V7.2.1（Room v10）安装包，从未覆盖安装，因此模拟器**正式库仍保持 `user_version=10`**，本轮前后两次只读副本核验均为 `conversations=26, messages=141, agent_runs=39, trial_groups=0, trial_adoptions=0` 零变化（源码与隔离测试包 `.validation` 为 Room v11，正式包与隔离包数据完全隔离）。需要 Room v11 的 V8.3 APK 时请明确说「打包」或「打包并装机」；装机升级后 Room 会非破坏升到 v11，届时**不能再直接覆盖装回 v10 留档旧包**。
  - **后续补充（2026-12-28 用户明确要求「打包一下」后执行）**：已执行不带 `-PisolatedTest` 的正式 `:app:assembleDebug`（`--rerun-tasks` 强制全量重跑）并归档为 `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v8.3-room11.apk`：包名经 `aapt` 核验为 `com.example.dalyoko`（非 `.validation` 隔离包），签名证书 SHA-256 `96e067ed08f14026a36adafe8be0566cf33cd66777f0827171b7b02aa720e011` 与 `DALYOKO-v7.2.1-room10.apk` 完全一致（可直接覆盖安装），大小 24,372,571 字节，SHA-256 `71cd9e5aafeec3a25f2a4ec814d0982a0ec32fef61f6fcee09b7fe21d95849df`。**仅归档未装机**，模拟器正式包与正式库仍未改动，Gradle 守护进程已在打包后停止。
- **网络、凭据与设备边界**：全程离线合成数据、内存库/独立文件库、假 Provider 与离线演示模式，**零真实 API 调用**；备份测试只植入合成哨兵字符串验证「密钥绝不进备份」，未读取任何真实 key 或聊天正文。测试仅使用 x86_64 模拟器 `emulator-5554`（Pixel 7 API 36，Android 16，**2 GB RAM / 2 核**）上的隔离包 `com.example.dalyoko.validation` 与测试壳 `.validation.test`，从未操作 arm64 物理真机。

---

## 一、文件回滚 Bug 34–40 逐项根因、修复与测试

| 编号 | 源码核实根因 | 修复实现（`FileSnapshotRollback.kt` / `AppDatabase.kt` / `TaskCoordinator.kt`） | 测试方法（先 RED 后 GREEN） |
| --- | --- | --- | --- |
| **34 (P0)** | ① 快照在 `persistAndVerifySnapshot` 单独落库后才 `insertIgnore(opRow)`，两步无统一事务：若进程在两者之间被杀或操作记录写入失败，会留下**没有对应操作记录**的 `file_snapshots`；② 回滚 `conflictReason` 只在 `pathOps.isNotEmpty()` 时才核对哈希，`pathOps.isEmpty()` 时直接走到 `existedBefore=false → deleteFile` 或 `true → restoreBytes` 覆盖/删除用户后来创建/编辑的文件 | ① `SnapshottingTool` 新增可选 `db: AppDatabase?` 参数并由 `TaskCoordinator` 传入：当 `operations != null && db != null` 时，**`persistAndVerifySnapshot` 与 `PREPARED` `opRow` 的 `insertIgnore` 放进同一个 `db.withTransaction`**，任一步失败整体回滚，绝不产生孤儿快照；② `rollback` 冲突前置条件增加硬门禁：`pathOps`（剔除未写文件的 `CONFLICT` 审批拦截记录后）为空、无已提交证据（`committedOps.isEmpty()`）或缺少 `expectedFinalHash` 一律判冲突/失败并保留当前文件（提示可安全恢复为副本）；当全运行零已提交证据时**完全不触碰任何工作区磁盘字节** | `bug34MissingOperationRecordSnapshotNeverOverwritesOrDeletesUserFilesAndAtomicWriteRollsBackSnapshot`（含代理注入 `insertIgnore` 抛异常验证快照与操作记录同事务回滚为 0 行） |
| **35 (P0)** | `workspaceForRun` 在 `workspaceKey` 目录不存在/为空时回退 `workspaceProvider()`（默认 `appWorkspace()` 真实默认工作区）；`FileOperationRecovery` 默认 `workspaceResolver` 失败回退 `appWorkspace()`；且 `WorkspaceFiles` 构造函数 `init` 对不存在的目录执行 `mkdirs()`，会把已删沙盒重建成空目录 | 新增顶层严格解析 `resolveStrictExistingWorkspaceDir(rawKey)`：**先检查 `exists() && isDirectory && !isSymbolicLink` 再构造 `WorkspaceFiles`**（绝不触发 `mkdirs()` 复活已删目录），canonical 路径再次校验。`rollback` 对记录过 `workspaceKey` 的运行严格解析：目录缺失、不可用或跨多工作区一律抛 `IllegalStateException("原始工作区…不可用（WORKSPACE_UNAVAILABLE），已拒绝回退到默认工作区")`，绝不回退默认目录；`rollbackDiff` 同样拒绝猜测；`FileOperationRecovery` 默认解析器改严格非空安全，缺失目录仅把 DB 记录转 `PENDING_REVIEW`（不读写文件、不建目录）。新增 `restoreAsCopyToDirectory(runId, relativePath, targetDirectory)`：当用户**明确指定导出目录**（先验存在性）时，即使原沙盒已删除也能把快照导出到该目录，原工作区与默认工作区均不动 | `bug35MissingOriginalWorkspaceNeverFallsBackOrRecreatesDirOrTouchesDefaultWorkspace` |
| **36 (P0)** | 回滚循环结束后才统一 `db.withTransaction { markRolledBack(...) }`：若恢复完 A、B、C 后应用被杀，DB 仍显示 5 个均未回滚；下次重试看到 A/B/C 哈希已不等于 Agent 最终哈希，误判为「用户后续修改」冲突，D/E 已回滚而 DB 不一致 | **单文件原子状态机 + 幂等目标识别**：每个文件在持有 `WorkspacePathLocks` 锁内完成写回/删除并回读校验后，**立刻在该锁内、用 `NonCancellable` 包住独立单文件事务**更新该快照 `rolledBackAt` 与该路径 `file_operations` 为 `ROLLED_BACK`（无需新增列或枚举，利用既有字段构成可恢复状态）。循环开头先做**目标态幂等判定**（`existedBefore=true` 且 `currentHash == preImageSha`、或 `existedBefore=false` 且当前已不存在）：已达目标态直接补记 `rolledBackAt` 与操作 `ROLLED_BACK`，不误报冲突、不重写文件；摘要步骤仍每次回滚只写一条（保持既有步骤计数契约） | `bug36PartialRollbackInterruptedBeforeDbCommitConvergesCleanlyOnRetry`（模拟前 3 个文件已写回磁盘但 DB 未标记的崩溃现场，重试 0 冲突、5 个全部一致落库且二次重试零动作） |
| **37 (P0)** | 回滚用 `sha256HexBytes(snapshot.content)` 当 `preImageHash`，写回后再算 `sha256` 比对——这是「拿被测文件自己的哈希校验它自己」，只要 DB 里 `content` 损坏成 X′，算出来 H(X′) 与写回后 H(X′) 恒等通过，把损坏字节当真原文件写回 | `FileSnapshotEntity` 新增 `originalSha256: String?`、`originalSizeBytes: Long?`（Room v11 非破坏加列，创建快照时写入 `sha256(preBytes)` 与 `preBytes.size`）；新增 `snapshotImageProblem(snapshot, pathOps)` 三重交叉校验：① `content` 的 SHA-256 == `snapshot.originalSha256`（非空时），② 字节长度 == `originalSizeBytes`（非空时），③ `content` SHA-256 == **该路径首次操作记录 `preHash`**（按时间最早的非空 `preHash` 交叉验证，对旧记录 `originalSha256` 为空也生效）；任一不符即拒绝回滚覆盖，`restoreAsCopy` 与 `restoreAsCopyToDirectory` 也拒绝把损坏字节当原件导出 | `bug37CorruptedSnapshotBytesRejectedByOriginalHashAndLegacyPreHashCrossCheck`（含 `originalSha256` 非空损坏、`originalSha256` 置空靠 `preHash` 交叉兜底、拒绝导出损坏副本与完好正向恢复） |
| **38 (P1)** | 每个文件恢复后释放路径锁，所有文件的 DB `rolledBackAt` 在循环结束后才统一写 → 锁释放后别的任务改了文件 A，最后统一把 A 也标成已回滚，用户看到的终态与记录不符 | 与 Bug 36 同一套「锁内恢复 → 锁内单文件立即事务落库 → 释放锁后再触发完成回调 `onAfterFilePersistedHook`」：每个文件在释放路径锁之前其回滚状态已在 Room 持久化；后续并发再写入发生在已落库之后，不会被倒填成「已回滚」。分支采用/普通写入 `SnapshottingTool` 与回滚本就共用同一 `WorkspacePathLocks` 互斥表（同一文件同一时刻串行） | `bug38RollbackPersistsEachFileStateInsideLockBeforeMovingToNext`（在完成钩子内断言 DB `rolledBackAt != null` 并在钩子里改写 `a.txt` 验证后续修改保持原样） |
| **39 (P1)** | `rollbackDiff` 用 `ws.readText(canonical).text`（内部硬压回 `MAX_READ_BYTES = 64 KiB`）对比完整快照文本，200 KiB 相同文件也把后 136 KiB 全显示为新增行；读取失败还用 `""` 空串冒充当前内容 | 改读 `ws.readBytesIfExists(canonical, MAX_SNAPSHOT_BYTES)` 完整字节：① 先按 **完整 SHA-256 比较**，哈希相同直接返回 `DiffKind.SAME` 一致性行（0 虚假增删行）；② `content IS NULL` 缺失、读取失败或含 NUL 二进制分别返回**明确标注**的状态行（绝不用空串冒充失败读取）；③ 二进制或超 512 KiB 大文件返回带精确大小与 SHA-256 摘要的版本元信息行（标明只展示版本元信息，不伪造逐行 diff）；④ 512 KiB 内文本做**完整全文** `diffTextLines` | `bug39RollbackDiffComparesFullFileBytesAndHashesNot64KiBPrefixedStrings`（约 210 KiB 全文相同 0 增删行；第 6,000 行（约 170 KiB 处、超 64 KiB 两倍多）改动被精确捕获且差异行数 < 20） |
| **40 (P2)** | `restoreAsCopy` 对 `snapshot.content ?: ByteArray(0)` 直接写副本：当 `existedBefore=false`（本轮任务新建的文件）时凭空生成一个 0 字节「原始副本」，语义错误且误导用户 | `restoreAsCopy` 与 `restoreAsCopyToDirectory` 对 `!snapshot.existedBefore` 直接抛 `IllegalArgumentException("该文件由本轮任务新建，没有可供恢复的历史版本…")`，不产生任何空文件；另提供独立操作 `saveCurrentVersionAsCopy`（文件名 `*.current-copy.*`）供用户显式备份**当前版本**副本（原子写、重名自动加序号） | `bug40AgentCreatedFileRestoreCopyRefusedAndSeparateCurrentVersionCopyProvided` |

**3 处既有测试夹具同步说明（诚实记录）**：原 `FileRollbackInstrumentedTest`（2 个方法）与 `SimilarPatternIntegrityInstrumentedTest` 的 `rb2` 正向对照此前**正是把 Bug 34 的不安全行为当预期**（快照无操作记录、文件已被改动仍期望自动覆盖/删除成功）。按 Bug 34 新安全契约，这 3 处夹具已改为与生产一致的**带 `file_operations` 日志记录**的写法（前两者给 `SnapshottingTool` 传 `operations` 与 `db`；`rb2` 插入对应 `COMMITTED` 且 `snapshotId` 匹配的操作记录），它们在修复后依然通过；真正「无操作记录快照」的拒绝行为由新的 Bug 34 测试专门覆盖。另外两处测试寿命修复：① `V6AcceptanceInstrumentedTest.draftSurvives...` 原先 `viewModelScope.cancel()` 未 `join()` 就 `db.close()` 存在取消竞态（运行中偶发 `connection pool closed`），改为 `cancel()` + `join()` 等协程退出后再关库；② `contextEditorSheetComposeAddPin...` 原只造 1 轮对话（全部在默认保留最近 3 轮内），旧代码靠把最近轮也重复摘要才产生摘要卡，现改为造 **5 轮对话**（保留最近 3 轮、前 2 轮进入摘要候选）继续验证「固定约束 + 摘要卡 + 跳原文」原意。

---

## 二、长对话上下文 Bug 41–49 逐项根因、修复与测试

| 编号 | 源码核实根因 | 修复实现（`ContextSegments.kt` / `ContextCompactor.kt` / `EditableContextEngine.kt` / `ChatViewModel.kt` / `ContextEditorSheet.kt`） | 测试方法（先 RED 后 GREEN） |
| --- | --- | --- | --- |
| **41 (P0)** | `selectSegmentsForSummary` 只取最近 K 个 `USER` 消息文本放 `recentUserOriginals`，而包含这些用户消息的整个分段（含同轮助手回答与工具结果）被排除出 `candidates` → 压缩后最近 3 轮只剩用户提问，助手写出的方案/剧情/公式推导全部消失 | 新增 `buildConversationTurns`（按用户消息切分完整回合，包含后续助手回答、工具调用与工具结果）与 `formatRecentTurnMessages`；`SegmentSelection` 新增 `recentTurnEntries`（最近 K 个完整回合全部消息带角色标签的原文列表）与 `recentMessageIds`（全部保留消息 ID，供调用方核对不重复入摘要）；`candidates` 严格排除所有保留消息且去掉 `.ifEmpty { segments.take(1) }` 冗余兜底（全部分支已在最近保留轮内时不重复摘要浪费调用）；`EditableContextEngine.buildCheckpointBundle` 新增可选 `recentTurnEntries` 参数写入 `<recent-context>`（未传时保持旧 `recentUserOriginals` 格式完全兼容）；`compactContext`（`/compact` 快捷压缩）同样通过 `ContextCompactor.checkpointUserContent` 新可选参数写入最近完整轮原文。默认仍是「完整保留」最近 K 轮用户+助手+工具链 | JVM `bug41RecentTurnsRetainAssistantAnswersAndToolChainNotOnlyUserQuestions` + 设备端到端 `editableCompactRetainsRecentAssistantAnswersAndRejectsOverLimitExplicitWithoutSummaryGeneration`（22 轮 OC 合成剧情：第 19/20/21 轮助手剧情原文进 `<recent-context>`，早期轮在 `<context-summary>`） |
| **42 (P1)** | 评审基于 V8.1：分段缓存键只有节点内容哈希 `segmentKey`，不区分演示本地截取摘要与真实模型摘要 | **V8.2 已实现修复**：V8.2 `segmentSummaryCacheKey` 加入 `demoMode`、`profileId`、`model`（`seg1|demo|...` / `seg1|real|...`），V8.3 进一步升级为 `seg2` 格式显式写入来源类型 `demo-extractive` vs `remote-model`（见 Bug 43）。本轮补防回归守卫确保 V8.2 修复不被未来改动回退 | `bug42DemoSummaryCacheNeverHitsRealSummaryLookupRegressionGuard`（V8.2 已绿，作为防回归守卫保留）+ V8.2 既有 `prewarmCacheInvalidatedOnDemoFlipAndSegmentCacheKeyNamespaced` |
| **43 (P1)** | 即使加了模型 ID，摘要提示词版本、分段策略或最大摘要长度策略变化后仍会命中旧缓存 | 新增 `CURRENT_SUMMARY_POLICY_VERSION = 2` 常量与 `segmentSummaryCacheKey` 第 5 参数 `summaryPolicyVersion`（默认当前版本），缓存键改为 `seg2|p<版本>|<demo-extractive|remote-model>|<profileId>|<model>|<segmentKey>`：把演示来源类型、服务商配置、模型、摘要策略/提示词版本与分段窗口规则版本（滑窗分段随策略版本号升级隔离）全部绑定进缓存主键，绝不跨策略静默复用。预览与执行共用同一 key 构造函数 | JVM `bug43CacheKeySeparatesPolicyVersionModelAndDemoSource`（策略版本不同、模型不同、demo 与真实不同分别产生不同 key） |
| **44 (P1)** | `buildSegments` 把每条消息体截成 `take(2000)` 给 `transcript`，却把**完整未截断的 `m.content`** 喂给 `extractKeywords`：第 9000 字的关键词能被索引选中，但摘要模型收到的片段正文只有前 2000 字 | 对长度 ≤ `maxPerMessageChars`（默认 2000）的普通消息：**分组、transcript、`nodeKeys` 与 `segmentKey` 计算与旧逻辑逐字保持一致**（零回归）；对超过窗口的长消息：先用 `slidingWindows` 生成**窗口大小 `maxPerMessageChars`、重叠约 10%（200 字）**的滑窗，每个窗口独立成段并记录 `sourceSpans`（`SegmentSourceSpan(messageId, startOffset, endOffset)`），`nodeKeys` 加入偏移区间确保同一条长消息各窗口 `segmentKey` 唯一，`title` 附 `[start–end 字]` 溯源区间，**关键词严格从该窗口文本提取**（绝不从被截掉的尾部提取），保证每个索引关键词都在该段 `transcript` 中 | JVM `bug44LongMessageSlidingWindowsCoverEveryCharAndKeywordsMatchWindowTranscript`（10,000 字消息 6 个滑窗，`sourceSpans` 覆盖全部 `[0, 10000)` 无空洞、首尾标记均在、`相对论效应` 在第 8500 字可被关键词索引命中且关键词-正文一致性全部成立） |
| **45 (P1)** | `ContextCompactor.buildTranscript` 超 120,000 字直接 `take(half) + "…（中间较早的冗余记录已省略）…" + takeLast(half)` 把中间几十万字（含剧情设定与承诺）整段丢弃；单消息超 16,000 字也直接剪中段 | 新增 `ContextCompactor.buildFullCoverageChunks(path, maxChars)`：按时间顺序逐消息生成块，超长单消息按连续重叠窗口切片并标注 `[本消息连续分片 i/n 字符 s–e]`（全部切片拼回等于原文），再按 `maxChars` 装箱成多个连续分片——**全量覆盖、无中段省略**；普通不超预算对话只返回 1 个分片且与旧 `buildTranscript` 输出格式一致。新增挂起编排函数 `summarizeLayers`（L1 逐分片摘要 → 按 `MAX_MERGE_INPUT_CHARS` 分批做 L2 章节合并 → 递归归并至一次 L3 终合并），串行 `suspend` 执行遇 `CancellationException` 立即向上传播、不再发起后续调用。`ChatViewModel` 用户主动 `/compact`（非演示）改走该分层摘要路径（普通对话仍 1 次模型调用）；后台预热保持单次本地/单次模型行为避免后台意外多倍扣费 | JVM `bug45FullCoverageChunksIncludeAllMiddleTurnsAndOversizedMessageParts`（110 轮约 110 万字合成对话全部 110 个用户与助手标记 0 丢失 + 6 万字单消息中段标记齐全）、`bug45LayeredSummaryCoversAllChunksAndPropagatesCancellation`（每层调用计数与第 2 片抛 `CancellationException` 后不进入合并） |
| **46 (P1)** | `computeContextPreview` 调 `buildCheckpointBundle` 第三个参数 `explicitRefs` 传死 `emptyList()`，而 `runEditableCompact` 传真实 `explicitRefs` → 用户手动引用了 15,000 token 消息时预览仍显示减少 83%，实际只减 33% | 抽取共用私有方法 `loadEditorPinsAndRefs`（同时供 `computeContextPreview`/`computePreviewBundle` 与 `runEditableCompact` 调用）与 `buildEditorPreviewInputs`：预览与正式生成用**完全相同的** `pins`、`explicitRefs`、`segs`/`sel` 与 `<recent-context>` 输入，仅摘要正文用「已缓存真实摘要或占位估计」代替新生成结果；`ContextPreview` 新增 `explicitRefCount`（界面明确显示「已计入 X 条显式引用消息原文（与实际生成一致）」）与 `selectionWarning` | `bug46ContextPreviewUsesSameExplicitRefsAsActualExecution`（预览 `bundle.rootUserText` 包含显式引用长文原文且 `preview.explicitRefCount == 1`） |
| **47 (P2)** | `reductionRatio` 计算对 `(v4Tokens - v6Tokens)` 套 `coerceAtLeast(0L)`，上下文变长时负值被压成 0，界面显示「预计减少 0%」 | 去掉 `.coerceAtLeast(0L)` 保留正负号；新增顶层 `reductionSummaryText(ratio)`：`ratio > 0.0005` → `预计减少 N%`；`ratio < -0.0005` → `预计增加 N%`；否则 `预计基本不变`。`ContextEditorSheet` 预览行与 `runEditableCompact` 完成提示均改用该函数（顺带显示 `v6InputTokens/v4InputTokens` 数值） | JVM `bug47NegativeReductionRatioPreservedAndLabelShowsIncrease`（小分支+大引用 v6>v4 时 ratio 为负且标签含「增加 60%」、0 时「基本不变」） |
| **48 (P1)** | `explicitSegmentKeys` 在 `maxSummarySegments` 检查之前全部 `chosen.add`，显式选 30 段会产出 30 个摘要请求突破 16 段上限 | 采用评审两种方案中的**明确硬上限、绝不静默截断**方案并在三层一致执行：① `toggleEditorSegment` 勾选第 17 段时拒绝加入并明确提示「最多同时显式选择 16 个摘要段，请先取消部分已选段」，原有已选 16 段一个不少；② `selectSegmentsForSummary` 当匹配的显式段数 > `maxSummarySegments` 直接抛 `IllegalArgumentException`（含上限数值 16），绝不返回超额列表；③ `runEditableCompact` 在生成前预检超出直接抛出拒绝（**0 次摘要生成、不写检查点**）；预览 `computeContextPreview` 不静默丢已选也不崩溃，返回 `selectionWarning` 与原有选中段提示，编辑器预览文案也把原来写死的误导性「0 模型调用」改为真实的「缓存复用 X 段，其余 Y 段待新生成」 | JVM `bug48ExplicitSegmentSelectionOverHardCapRejectedLoudlyNeverSilentOverrun`（30 段抛错、16 段正向通过）+ 设备 `editableCompactRetainsRecentAssistantAnswersAndRejectsOverLimitExplicitWithoutSummaryGeneration`（UI 勾选守卫与后端绕过 `draft` 强塞 17 真实 key 的执行入口拒绝且不写新检查点） |
| **49 (P2)** | 演示模式 `generate` 是 `summarizeSegmentLocally` 本地截取，但 `summarizeWithCache` 仍 `calls++` 计入 `modelCallsMade`，界面显示「新摘要模型调用 X 次」误导用户以为离线调了模型 | `SummarizeStats` 新增 `localGenerated: Int = 0`，`summarizeWithCache` 新增 `isLocalGenerate: Boolean = false` 参数：为 `true` 时未命中缓存只累加 `localGenerated`、**不增加 `modelCallsMade`**；命中缓存时两者均不加。`runEditableCompact` 传入 `isLocalGenerate = demo`，完成提示在纯演示本地生成时明确写「本地截取生成 X 段（离线演示 0 次模型调用）」 | JVM `bug49LocalDemoGenerateCountedSeparatelyFromModelCalls`（本地生成 2 段 `modelCallsMade == 0 && localGenerated == 2`，二次缓存命中两者均 0；真实模式仍计 `modelCallsMade`） |

---

## 三、数据完整性自检 Bug 50–53（保持默认只读，扩至 8 个维度）

- **实现位置**：`DataIntegrityAudit.kt`（`DataIntegrityAudit.runAudit(deepSnapshotHashCheck: Boolean = true)`）、`DataIntegrityAuditDialog.kt`（弹窗实时显示动态维度数而非硬编码 `7`，新增「深度自检（含快照字节哈希）↔ 快速自检（仅结构）」切换按钮与「一致性读事务完成 · 自检时活跃任务 N · 耗时 X ms」状态行；既有「二次确认后才执行安全对账」独立维护按钮保持不变）。
- **维度总数**：由 7 扩展为 **8**——跨会话父节点并入第 1 项 `messages`、快照深度哈希并入第 3 项 `file_snapshots`，新增独立第 8 项 `message_cycles`（原 2/4/5/6/7 项保留）。V8.1 自检集成测试与弹窗 Compose 测试已同步更新到 8 维度（补播 2 节点环数据验证 8 项全部能报非 PASS、健康基线 8 项全部 PASS 且两次只读检查计数完全一致）。

| 编号 | 根因 | 修复 | 测试 |
| --- | --- | --- | --- |
| **50 (P1)** | 原孤立 SQL 只查 `NOT EXISTS (SELECT 1 FROM messages p WHERE p.id = m.parentId)`：父节点存在但属于另一会话时不计异常 | 新增 `crossConvParents` 查询（父节点 `p.conversationId != m.conversationId` 单独计数），孤立判定改为 `p.id = m.parentId AND p.conversationId = m.conversationId`，报告计数合并并在 summary/detail 明确写出「跨会话父节点 N 条」；`currentLeafId` 原有跨会话检查保留 | `bug50AuditDetectsCrossConversationParentLink` |
| **51 (P1)** | 自检无环路检查；评审另问 `reconstructPath` 是否防环 | 自检新增 `message_cycles` 维度：只读取 `id, parentId` 两列，用**迭代三色标记**（UNVISITED/VISITING/FINISHED + `posInPath` 定位当前路径环起点）统计**实际参与环路的节点数**（自环计 1，多节点环计成员数），严格 **O(n) 时间、O(n) 内存、零递归爆栈**；发现环标 `ISSUE`，detail 说明不改数据、可从分支树导出另建干净分支。同时核实既有 `HarnessRepository.reconstructPath` 已有 `visited` 集合防环（不会死循环），并补测试断言 | `bug51AuditDetectsMessageCyclesIterativelyInLinearTime`（小样本 `A↔B↔C` 3 节点环 + 1 个自环精确检出 4 个环节点；**5,000 节点链尾接 2,500 节点大环**总环节点计数精确 2,500（与前面 4 个累计 2,504）且 O(n) 在毫秒级完成、`reconstructPath` 不超时） |
| **52 (P1)** | 快照检查只有 `WHERE existedBefore = 1 AND content IS NULL`：300 KiB 快照只剩 30 KiB 非空字节仍报「均保留原始字节」 | `file_snapshots` 维度在深度模式（默认开启）下逐行计算 `content` SHA-256 与长度，对照 `originalSha256`/`originalSizeBytes` 并与首条 `file_operations.preHash` 交叉核对，任一不符计入异常；`deepSnapshotHashCheck = false` 快速模式只查非空结构（弹窗可一键切换） | `bug52AuditSnapshotHashIntegrityDetectsNonNullCorruptedBytesAndSupportsQuickMode`（非空但哈希/长度错配被深度模式判 `ISSUE` 且说明含哈希/不一致，快速模式 PASS） |
| **53 (P2)** | 自检多个查询在 IO 线程顺序裸跑，Agent 并发写库时报告混入不同时间点的状态 | **所有数据库结构 SELECT 检查放进同一个 `db.withTransaction` 一致性读事务**；附件本地文件 `File.isFile` 磁盘存在性检查**移到事务外**执行（遵循评审「避免长时间占用数据库事务」建议）。`DataIntegrityAuditReport` 新增 `startedAt`/`finishedAt`/`activeTasksDuringAudit`/`checkedRecordCount`/`consistentReadTransaction` 元数据字段并写入 `toPlainText()` | `bug53AuditRunsStructuralChecksInConsistentReadTransactionAndReportsMetadata`（标志为 true、时间单调、活跃 RUNNING 任务计数准确、并发写线程同时运行时不崩溃） |

---

## 四、评审特别推荐的「可迁移完整备份（.dalyoko）」已实现（引擎 + 设置页 UI）

新增模块：`app/src/main/java/com/example/dalyoko/data/backup/DalyokoBackupEngine.kt`（引擎）与 `app/src/main/java/com/example/dalyoko/ui/settings/BackupRestoreDialog.kt`（设置页「数据安全与自检」区新增「完整备份与恢复（.dalyoko，不含密钥）」入口弹窗，SAF `CreateDocument`/`OpenDocument` 选位置，**零新增存储权限**）。

### 4.1 `.dalyoko` ZIP 容器结构（标准 `java.util.zip`）

```text
portable.dalyoko (ZIP)
├── manifest.json               # formatVersion=1, createdAt, excludesCredentials=true, 各类计数, attachmentBlobs(id->blob路径) 映射
├── checksums.json              # 除自身外所有条目的 {sha256, sizeBytes} 清单
├── tables/
│   ├── conversations.json      # 会话全列（id, title, currentLeafId, modelId, workspaceId 等）
│   ├── messages.json           # 全部历史分支节点的完整行（含 parentId、role、content、toolCallsJson、usageJson 等）
│   ├── attachments.json        # 附件元数据行（导出时的 localPath 仅作记录，恢复时重写为新设备本地文件路径）
│   ├── context_pins.json       # 固定事实/硬约束
│   └── context_references.json # 手动引用
└── blobs/<sha256>.bin          # 按内容 SHA-256 寻址去重的附件原始字节（多附件同内容只存一份，流式 64 KiB 拷贝）
```

### 4.2 核心安全与恢复不变量

1. **默认绝不导出凭据**：只导出上述 5 张业务表与附件 blob；不碰 `SharedPreferences`、`ApiKeyStore`、DataStore 或任何密钥库。测试在 SharedPreferences 植入合成密钥哨兵字符串并解压 ZIP 逐条目扫描确认 **0 命中**。
2. **先写临时文件、自校验通过后才原子替换**：导出写入同目录唯一 `*.partial-<uuid>.tmp`（带可注入 `simulateQuotaBytes` 模拟磁盘配额耗尽故障点），写完 close 后先对 tmp 文件跑完整自检 `verifyBackup`，通过后使用 `Files.move(..., REPLACE_EXISTING, ATOMIC_MOVE)` 原子替换目标；任何 I/O/配额异常都删除 tmp、**保留原数据库零改动与上一份完好备份逐字节不变**，目标原先不存在时不留任何半成品 `.dalyoko` 或 `.tmp`。
3. **校验与恢复严格分离**：`verifyBackup` 用 `ZipInputStream` **单遍流式计算**每个条目 SHA-256 与字节数（blob 不整载内存），核对与 `checksums.json` **集合完全相等（无缺失、无多余）** 且每个哈希/长度一致；校验 `manifest` 的 `attachmentBlobs` 引用存在且 blob 文件名哈希等于内容哈希；解析消息表做**同会话父节点完整性**与**迭代防环检查**。任何一项不过返回 `ok=false`。
4. **恢复前先完整校验再事务写入**：`restoreBackupIntoTarget` 先跑同一套 `verifyBackup`——失败直接返回 `ok=false`，**目标数据库一行不写**。通过后把校验过的 blob 流式落到临时暂存目录，在**单个 Room `withTransaction`（开启 `PRAGMA defer_foreign_keys = ON`）** 内按 `conversations → messages → attachments → pins/refs` 顺序插入：
   - **`MERGE_ORIGINAL_IDS`（合并恢复，保留原 ID，不覆盖已有）**：`INSERT` 使用 `CONFLICT_IGNORE`，目标已有同 ID 行绝不覆盖；附件文件写入本机 `filesDir/restored-attachments/` 下**以恢复行 ID 命名的全新物理文件**并回读校验 SHA-256，行的 `localPath` 指向该新路径——因此**源设备文件随后被删除也不影响恢复结果**（在新设备独立存在）；若行已存在跳过则不写文件。
   - **`INDEPENDENT_COPY`（独立副本，全新 ID）**：为会话、消息、附件、pin、引用生成全新 ID 映射，一致重写 `conversationId`、`parentId`、`currentLeafId`、`attachment.messageId`、`pin.sourceMessageId/branchLeafId`、`ref.targetId/branchLeafId`——即使把同一份备份导入**已包含原会话的同一个库**两次也零主键冲突，原数据纹丝不动。
   - 若事务异常回滚，已写入的本次新附件文件一并清理，不留孤儿文件。
5. **支持子集备份**：`exportBackup(..., conversationIds = setOf(...))` 只导出选定会话及其消息/附件/约束/引用。

### 4.3 核心验收标准实测结果（`DalyokoBackupInstrumentedTest` 4 项，全部通过）

- **验收标准「在一台从未安装 DALЁKO 的新设备上，仅凭完整备份文件，就能够恢复全部选定对话、分支结构和附件」**：用全新文件名的**空 Room 数据库文件**模拟全新设备，导入前会话数为 0；恢复后：
  - 会话总数与源一致，`currentLeafId` 与源一致，`reconstructPath` 得到的当前分支节点 ID 序列与源完全一致，**全部历史分支节点数（含分支 A 与分支 B 非当前叶分支）100% 恢复**且逐条 `content`/`parentId`/`role` 相等；
  - 固定事实 `context_pins`（2 条）与手动引用 `context_references` 完整恢复；
  - **删除源附件磁盘文件之后**，目标库 2 个附件在新路径下的文件仍全部存在、大小与字节哈希完整可读（二进制含 `0x00` 字节附件与中文文本附件均逐字节校验）；
  - 再对同一库执行 `INDEPENDENT_COPY`，会话数翻倍且原有行内容完全未变。
- **篡改与缺失拒绝**：分别篡改 `messages.json` 字节（保留旧 `checksums.json`）、翻转一个 blob 的第 1 字节、从 ZIP 删除一个 blob 条目——三种情况 `verifyBackup` 全部返回 `ok=false`，两种模式 `restoreBackupIntoTarget` 均返回 `ok=false` 且目标库会话数仍为 **0**。
- **模拟空间不足**：对已有完好备份写第二次时注入 600 字节配额中断，旧备份 SHA-256 前后完全相同、目录无 `.tmp` 残留、源库会话与消息数不变；对原本不存在的新目标注入中断后目标文件不存在。
- **子集导出**：仅导出 `bc-two` 时备份与恢复都只有 1 个会话（2 条消息），未选中的 `bc-one` 绝不混入。
- **UI 冒烟**：`BackupRestoreDialogInstrumentedTest` 真实 Compose 渲染弹窗并断言备份/导入按钮与「绝不导出 API Key」说明可见。

---

## 五、数据库升级测试矩阵与故障注入表落地

### 5.1 跨版本非破坏迁移测试矩阵（评审第五节第 4 条）

- **Room v11** `MIGRATION_10_11` 新增到 `AppDatabase.build` 的 `addMigrations` 列表末尾，严格非破坏。
- 既有 `DatabaseMigrationTest` **10 个测试方法**的版本断言从 10 更新为 **11**（覆盖 v1/v2/v3/v4/v6 及 v6→7、v7→8、v8→9、v9→10 连续路径一路升至 v11、新鲜 v11 库与幂等中断恢复）。
- 新增 `MigrationMatrixInstrumentedTest` **5 个测试方法**，在**真实磁盘 SQLite 文件**上用 `LegacyDatabaseFixture` 合成**无凭据匿名历史版本库**并注入多分支消息树与历史快照行：
  - `v7ToLatestMigrationMatrix...`、`v8ToLatestMigrationMatrix...`、`v9ToLatestMigrationMatrix...`、`v10ToLatestMigrationMatrix...`（v10 夹具由 v9 经真实 `MIGRATION_9_10` 迁移生成）：验证升级到 **11** 后 `user_version == 11`、原会话与 3 条双分支消息逐字未变、`reconstructPath` 沿两条不同叶重建出两条正确分支、历史快照 BLOB 字节未变且 **`originalSha256`/`originalSizeBytes` 已正确回填**；随后关闭库**再次打开**验证重复启动幂等（不重复回填、不丢数据）。
  - `freshV11OpenIdempotentAndStoresSnapshotHashOnNewWrites`：全新 v11 库经 DAO 写入带 `originalSha256` 的快照，重开后完整保留。
- 合计迁移测试 **15/15** 全部通过（`DatabaseMigrationTest` 10/10 + `MigrationMatrixInstrumentedTest` 5/5），干净全量中实测确认。
- 补充说明：Room 迁移本身在 SQLite 事务内执行，单步迁移失败由 SQLite 事务回滚保护，不会半迁移写坏库（`Migration` 执行器与 Room `RoomOpenHelper` 默认事务包裹保证）。

### 5.2 评审第五节第 5 条故障注入与状态机测试对照

| 评审要求的故障注入点 | 预期行为 | 对应已落地测试 |
| --- | --- | --- |
| 快照保存之后，操作记录创建之前 | 禁止无依据回滚 | `bug34…` Part 3（代理 `FileOperationDao.insertIgnore` 抛异常 → 同一 Room 事务回滚，`file_snapshots` 为 **0 行**、原文件未动）+ Part 1/2（人为孤儿快照禁止覆盖/删除） |
| PREPARED 写入后，文件写入之前 | 文件保持原状 | `faultInjectionReviewerTablePreparedBeforeWriteAndPreCommitWriteStates`（`FileOperationRecovery` 标 `FAILED`，原文件与「从未创建」状态完全不变） |
| 文件写入后，COMMITTED 之前 | 重启核对文件版本 | 既有 `ReliableFileUndoInstrumentedTest.crashBeforeCommitRecoveryNeverRewritesOrDeletesFiles`（已跑通回归：符合预期哈希标 `COMMITTED`、第三方未知内容标 `PENDING_REVIEW`，绝不二次写入）+ `V8.2` 自检维护测试 |
| 回滚第三个文件之后 | 前三个文件恢复状态可识别 | `bug36PartialRollbackInterruptedBeforeDbCommitConvergesCleanlyOnRetry`（前 3 个已写回原内容但 DB 未记的重试现场，幂等识别收敛、0 误冲突） |
| 回滚字节写入后，数据库更新前 | 重试不会覆盖新修改 | 单文件写回与 `NonCancellable` 单文件 DB 事务在同一 `WorkspacePathLocks` 锁内紧邻执行（消除窗口）+ `bug38RollbackPersistsEachFileStateInsideLockBeforeMovingToNext`（落库后立即有后续修改不被误标） |
| 摘要生成一半时取消 | 已生成缓存可复用，原分支保持完整 | JVM `bug45LayeredSummaryCoversAllChunksAndPropagatesCancellation`（第 2 片抛 `CancellationException` 立即停止、不再合并、输入未变；V6 缓存按 `segmentKey` 逐段独立落库，已生成段天然留在缓存表可复用） |
| 摘要生成时切换分支 | 禁止提交到错误分支 | 既有事务内守卫 `require(current?.currentLeafId == expectedLeaf)`（`ChatViewModel` 的 `runEditableCompact` 与 `compactContext` 均在写检查点事务内重读当前叶并校验，原有测试持续通过） |
| 用户阅读 PDF 后文件被替换 | 禁止确认新版本 | V8.2 已实现并回归通过：`V82FaultInjectionInstrumentedTest` 的 Bug 30 测试（本轮 15 类定向回归中再次全绿） |
| 备份生成一半时存储空间耗尽 | 保留原始数据和旧备份 | `DalyokoBackupInstrumentedTest.storageFullMidwayBackupPreservesOriginalDbAndPreviousGoodBackup`（临时 `.tmp` 写入超限中止删除、旧备份字节哈希不变、源库计数不变） |

---

## 六、TDD RED → GREEN 证据与干净全量验收数字

### 6.1 RED 证据（本机 `app/build/manual/overnight-2026-12-25/v83-2026-12-28/`）

- **JVM RED（`v83-jvm-red.log`）**：写入保持旧行为的默认参数/桩后先跑 `V83ContextIntegrityJvmTest`——**8 个测试方法 8 个全部失败（failures=8, errors=0）**，全部失败在 `java.lang.AssertionError` 业务断言上（最近轮缺助手回答、10,000 字被截成 1 段、缓存键不含策略版本、110 万字被压成 1 片省略中段、分层摘要未逐片执行、负数比例被压成 0、30 段显式选段未拒绝、本地生成被计入模型调用 2 次）。其中 `bug44` 关键词一致性断言在桩阶段精化为严格的「每段所有索引关键词都在该段 transcript 内」数学不变量后重跑 RED，确认最终版测试同样 **8/8 红**。
- **设备 RED（`v83-inst-red.log`）**：`V83RollbackContextAuditInstrumentedTest`、`MigrationMatrixInstrumentedTest`、`DalyokoBackupInstrumentedTest` 三类共 **22 项启动、19 项失败、0 错误**——**恰好是 19 个目标新测试全部红在预期断言**（Bug 34–40、46、50–53 共 12 项 + 迁移回填 4 项 + 备份 3 项），另外 3 项是防回归守卫（Bug 42 V8.2 已修守卫、PREPARED 不写文件保护守卫、全新 v11 显式字段写入守卫）如设计预期在修复前即通过。
- **合计修复前 RED 证明：27 个测试方法在旧实现上红灯**，日志全部归档在本机证据目录。

### 6.2 GREEN 过程摘要（串行构建，无并发 Gradle）

- 纯上下文 JVM 首轮 28 项 → 扩至 33 项 → 定向串行 **56 项 JVM 全过**（`v83-jvm-targeted-regression.log`）。
- 设备分批 GREEN（`v83-inst-green-batch1.log` 75 项初跑暴露 7 处问题：其中 5 处为测试夹具/期望值笔误或测试生命周期取消未 join，2 处为引擎细节即缺失工作区对账状态置 `PENDING_REVIEW` 与 `checksums.json` 自排除比较；后续逐批收敛）至 12 类 **75 项** 与最终 15 类定向回归及补测全部转绿（最终单项/小批 GREEN 记录 `v83-last2-green.log` 与 `v83-e2e-class-green.log`）。

### 6.3 最终干净全量离线验证（正式与隔离严格分开串行）

- **JVM 单元测试**（`:app:testDebugUnitTest --offline`，正式配置；结果目录先清空、递归解析 `TEST-*.xml`）：**248 项（45 个测试类），0 失败、0 错误、2 项既有条件跳过**，`exit=0`，用时 **24.8s**（在 V8.2 的 240 项基础上净增 8 个 `V83ContextIntegrityJvmTest` 测试方法，数字精确吻合）。日志 `clean-jvm.log`。
- **设备仪器测试**（`:app:connectedDebugAndroidTest -PisolatedTest=true --offline`，隔离包 `com.example.dalyoko.validation`；正式包与隔离包串行分开；跑前把已运行约 50 分钟的模拟器无 wipe 重启为全新 2 GB/2 核实例并先 `gradlew.bat --stop` 释放主机内存至 6,725.8 MB）：在全新模拟器上一次跑完，**247 项全部通过（0 失败、0 错误、0 跳过）**，`exit=0`，用时 **262.1s**（V8.2 的 222 项 + 本轮新增 25 个设备测试方法：回滚/自检 14 + 压缩端到端 1 + 迁移矩阵 5 + 备份引擎 4 + 备份弹窗 UI 1 = **25**，精确吻合）。其中迁移测试 `DatabaseMigrationTest` **10/10** 与 `MigrationMatrixInstrumentedTest` **5/5** 全过。日志 `clean-inst.log`。
- **Lint**（`:app:lintDebug --offline`，正式配置）：**0 Error、40 Warning、1 Hint**，`exit=0`，用时 **124.2s**——与既有精确基线完全一致，新增 `BackupRestoreDialog` 与改动文件 **0 新增警告/Hint**。日志 `clean-lint.log`。
- **提交与推送**：单个干净本地 commit，快进推送到 `https://github.com/Elhsin-Karte/DALYOKO` `main`（报告不内嵌自身 commit 哈希以避免自引用改变哈希；精确 commit SHA 与链接随交付摘要给出，并已用 `git rev-parse HEAD` 与 `git ls-remote origin refs/heads/main` 双向核验一致、工作区干净）。

---

## 七、主机内存安全记录（继续遵守「别把内存跑崩了 / 优化内存」）

- 全程单 Gradle 串行构建；测试模拟器固定 **2 GB RAM / 2 核**（`-no-snapshot-save -no-snapshot-load`，绝不 `-wipe-data`）。
- 跑干净设备全量前，关闭跑了多轮的旧模拟器并停止我们的空闲 Gradle 守护进程，主机 `FreePhysicalMemory` 即回升到 **6,725.8 MB**。
- 干净全量跑完后的最终清理（`final-memory-cleanup-v83.json`）：
  - 先卸载**仅隔离测试包** `.validation.test` 与 `.validation`，确认模拟器 `dalyoko` 相关包只剩 `package:com.example.dalyoko`；只读副本核验正式库 `(user_version=10, conversations=26, messages=141, agent_runs=39, trial_groups=0, trial_adoptions=0)` 未变，`pidof com.example.dalyoko` 为空；
  - 清理前（测试刚结束）`FreePhysicalMemory` **3,623.3 MB**（可用虚拟内存 16,056.3 MB）→ 关闭测试模拟器后 **7,105.0 MB**（回收 **3,481.7 MB**）→ `gradlew.bat --stop` 停止我们自己的 Gradle 守护进程后 **7,609.4 MB**（本步累计净增 **3,986.1 MB ≈ 3.89 GiB**，可用虚拟内存 **21,330.1 MB ≈ 20.83 GiB**）；
  - **用户应用进程关闭数 = 0，注册表/启动项/页面文件/电源等系统设置改动数 = 0**。

---

## 八、诚实边界：评审建议中尚未实现的长期产品功能（非本轮 Bug）

以下属于评审第五节/第六节标注的产品路线图建议（V9.0 及部分交互增强），本轮**未实现、不冒领**，如需继续做可以下一轮直接点名：
1. **Git 式分支命名 / 历史节点标签 / 书签时间线 UI**（评审五.1）：消息树非破坏基础已具备，但专门的「分支 Tag / 标签时间线」持久化表与界面未新增（避免再为纯建议扩大数据库迁移面）。
2. **持久化自动增量维护的 L0–L4 长期知识金字塔与「按需检索原文」自动注入**（评审 Bug 45 建议的完整版）：本轮已实现**不丢中段的连续分片 + L1→L2→L3 分层合并摘要**与**完整保留最近轮**（解决「110 万字压缩丢中段」与「最近助手回答消失」的实际 Bug），但尚未做「每新增一轮自动增量维护持久化章节摘要表」的后台调度器。
3. **Bug 43 中「提示由哪个模型生成旧摘要并选择沿用/重生成单段」的选择弹窗**：本轮先保证**缓存键严格隔离模型/策略/来源、绝不静默误用**（正确性优先）；手动「清掉该模型旧缓存强制全部重生成」的细粒度选择按钮属于 UX 便利增强，未单独做。
4. **评审五.3 独立的「模型将看到什么」七分类 Token 占比拆解页**（系统提示词/固定事实/历史摘要/最近对话/显式引用/附件/工具定义逐行百分比 + 每条消息状态徽标）：当前可编辑上下文预览已经用**同一套实际输入构造函数**计入固定事实、摘要、最近完整轮、显式引用、缓存复用段数和精确到「预计减少/增加 N%」的比例，但没有单独拆成 7 大类柱状百分比页。
5. **评审开头建议的百万字真实规模「Nyxis/Kaelon 全量导入 → 分支重建 → 压缩 → 完整导出 → 新设备恢复 → 逐条内容校验」终极演练**：本轮用**约 110 万字合成对话**验证了无中段省略分片（JVM），并用含多分支与二进制附件的多会话在全新空库验证了恢复一致性；尚未做**百万字级全链路（导入+试做/压缩+备份+跨库恢复+逐字节哈希）端到端大压测**（可作为下一轮的专项长跑压力测试，仅使用合成数据）。
