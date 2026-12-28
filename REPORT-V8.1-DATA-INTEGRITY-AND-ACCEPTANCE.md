# DALYOKO V8.1 数据完整性与验收可靠性专项报告（跨模块集成测试）

- 日期：2026-12-28（北京时间）
- 基线：V7.2.1（`1023928`，已在 GitHub `main`）之上实施外部评审第二轮 Bug 11–22 修复与评审推荐的**只读数据完整性自检**。
- Room 数据库：**保持 v10**（零表结构变更：`CONTENT_UNVERIFIED`/`INVALID_CONDITION` 存既有 `status` 字符串列；大文件撤销备份存文件系统按 `adoptionId` 寻址；自检只读 SQL/DAO。`DatabaseMigrationTest` 10/10 通过）。
- 权限与依赖：**未改 `AndroidManifest.xml`、未改 `app/build.gradle.kts`，零新增权限、零新增 Gradle 依赖**。
- **APK 与装机约定（按用户 2026-12-27 最新指示）**：本轮**不导出/不归档新 APK，也不 `adb install -r` 安装正式包**。本机最近归档的 `DALYOKO-v7.2.1-room10.apk` 属于上一轮 V7.2.1，**不含 V8.1 代码**；需要 V8.1 APK 时请明确说「打包」。
- **内存友好与设备边界**：用户提醒「别把内存跑崩了」后全程单线程串行执行（绝不并发两个 Gradle 构建），测试模拟器限制 **2 GB RAM / 2 核**（绝不 `-wipe-data`），高内存造数夹具改为 64 KiB 分块流式写入；测试完成后已关闭模拟器释放主机内存（正式 App 当时未在运行、数据库已关闭落盘）。全程离线合成数据，**未调用真实付费 API，未操作 arm64 物理真机**。

---

## 一、跨模块集成测试策略（不只是孤立单测）

按用户指定「测试类型——跨模块集成测试（Integration Testing）」，新增 **15 个跨模块集成测试方法**（`V81AcceptanceAndSearchIntegrationTest` 10 项 + `V81TrialIntegrityIntegrationTest` 5 项），全部联动真实组件而非只测孤立函数：

- **真实 Room 内存数据库 + 真实磁盘目录**：`WorkspaceFiles` 沙盒、冻结基准目录、分支持久副本目录、撤销备份目录与 `adopt` 写后文件读写全在真实文件系统执行。
- **试做全链路**：`TrialManager.createTrialGroup` → `executeBranch`（真实沙盒复制、`finalizeAttempt` 差异段计算/二进制快照持久化、`trial_file_changes` 落库）→ `adopt`（备份、PREPARED、写文件、哈希核验、ACTIVE）→ `undoAdoption`（哈希冲突预检、快照恢复、DB 变更行恢复、重启/Flow 查询）→ `resolveBranchFileContent` 与磁盘 `sha256` 核验。
- **验收全链路**：真实 `RunAcceptanceManager` + `TrialResultVerifier`（PDF 用 Android `PdfDocument` 现场生成真实 PDF 并由 `PdfRenderer` 解析页数校验）+ `planTurn` 补缺上下文构建 + 计数执行器（验证模型调用次数与提示词内容）。
- **UI → 管理器 → DB → 校验器 → Flow 跨模块链路**：Bug 11 通过 Compose 测试真实渲染 `RunAcceptanceSheet`、在输入框输入外部路径、**点击「添加外部项」按钮**，再直接核验数据库记录与重验状态；自检弹窗通过真实 Compose 渲染验证 7 项报告展示。
- **并发真实重叠窗口**：Bug 22 在 `verifyRun` 真实评估进行中（断言 `verifyJob.isActive` 确保窗口重叠）直接并发修改条件 JSON、插入新项、SQL 删除旧项，再核验后台结果落库后的 DB 终态。

---

## 二、Bug 11–22 逐项根因、修复与测试对照

| 编号 | 根因（源码核实） | 修复方案 | 跨模块集成测试方法 |
| --- | --- | --- | --- |
| **11 (P0)** | `RunAcceptanceSheet`「添加外部项」把旧项重建成 `ExpectedArtifactSpec`（漏带 `requiredSubstrings`/`minChars`）再调 `declareExpectations`，后者删光重建所有行并把 `consecutiveFailures` 清零 → 原关键词/minChars 变默认（RED 实测 `conditionJson` 变 `"{}"`），原本不合格的 `report.md` 直接变 `DELIVERED` | 新增 `RunAcceptanceManager.addExternalItem(runId, relativePath, label, format)`：**事务内只插入这一条新行**，并仅更新 `spec.expectedCount`，绝不删除或重写其它行；UI 按钮改调该方法。同时加固 `declareExpectations` 本身：仅当项的 `conditionJson/format/label/inputSeed/provider/model` 全部未变时才保留 `consecutiveFailures` 与 `lastAttemptFingerprint`（改变任一相关输入才重置） | `bug11_addExternalItemViaUiPreservesOriginalKeywordsMinCharsAndFailureCount`（Compose 点击链路） |
| **12 (P0)** | `evaluateItem` 对 `isPdf` 直接跳过关键词与 `minChars` 检查，格式合格即 `DELIVERED` | 新增 `RunArtifactStatuses.CONTENT_UNVERIFIED`（字符串列，Room 仍 v10）：PDF 格式/页数检查通过后**默认标 `CONTENT_UNVERIFIED`**，文案明确「格式与页面检查通过，尚未验证正文是否满足关键词要求…请人工确认」，计入待确认而不计 `deliveredCount`，整体绝不标「全部达标」；PDF 处于该状态时**不进入模型补缺**（避免盲目烧钱重生成可能已合格的 PDF）。新增 `confirmWorkspaceContentItem(itemId, confirmed)` 与 UI「确认内容达标」按钮：**人工确认与当前文件 SHA-256 绑定**，确认后文件字节一旦变化自动失效回到 `CONTENT_UNVERIFIED`（亦支持「撤销人工内容确认」） | `bug12_pdfKeywordRequirementNotAutoPassedAndHashBoundUserConfirmWorks`（真实生成 PDF + `PdfRenderer` 页检 + 哈希绑定失效） |
| **13 (P0)** | `decodeCondition` 用 `runCatching{...}.getOrDefault(ArtifactConditionDto())`，JSON 损坏静默降级为 `requiredSubstrings=[]`、`minChars=1`（RED 实测损坏 JSON 直接变 `DELIVERED`） | 删除吞错回退，改 `decodeAcceptanceConditionStrict`（空白串/语法损坏/非 JSON 对象/字段类型错误/`minChars < 0` 一律抛异常；合法 JSON 对象兼容旧版省略默认值字段的编码）。`evaluateItem` 入口先校验条件：损坏项一律标 **`RunArtifactStatuses.INVALID_CONDITION`**（UI 显示「条件损坏（禁止自动验收/补缺）」），禁止自动通过；`retryMissingItems` 与补缺提示词构建均排除并拒绝为 `INVALID_CONDITION` 生成提示词（0 模型调用） | `bug13_corruptConditionJsonNeverDowngradesStandardAndBlocksRetryPrompt`（4 种损坏/负值/非对象/空串样本） |
| **14 (P0)** | ① 分支目标 `preBytes` 仅 ≤1 MiB 入 DB（`1 MiB - 1` 与 `1 MiB` 实测撤销成功，**`1 MiB + 1 = 1048577` 实测撤销失败**），二进制 `segmentsJson="[]"` 无法还原 >1 MiB 前内容；② `restoreBranchToPre` legacy 分支**先 upsert DB 差异行后验哈希**，且用全新随机 UUID 当主键导致失败时插入第二条重复路径行（RED 实测路径行数从 1 变 2、`changeType` 被改成文本 `MODIFIED`）；③ 工作区目标多 MiB `preBytes` BLOB 未限大小存在 Android CursorWindow（~2 MiB）爆行风险 | **双层原图备份**（零表结构变更）：写库/写目标前先把所有非空 `targetBytesBefore` 原子写入 `trialResult/adoption-backups/<adoptionId>/before.bin` 并回读核对 `sha256 == preHash`（备份失败直接拒绝采用）；DB `preBytes` 只存 ≤512 KiB 小文件避免 CursorWindow 爆行（小文件采用成功转 ACTIVE 后即清理冗余磁盘副本，大文件保留磁盘备份至撤销成功）。**重写 `restoreBranchToPre` 顺序**：先取得校验过的原图字节（DB `preBytes` 或核验过哈希的 `before.bin`）→ 在捕获一次的同一目录句柄 `snapDir` 下原子写快照文件并回读验 `sha256 == preHash` → 才用**原行 `id`** 更新 `trial_file_changes`（绝不插重复新 UUID 行）→ 最终再验 `resolveBranchFileContent` 哈希。纯 legacy 无字节记录**先在内存算出候选字节并验证哈希 == `preHash`** 才允许落盘；凡失败一律不碰 DB 行和目标文件并保留备份，撤销成功才删除备份并标 `UNDONE`（启动对账 `UNDONE` 亦同步清理备份） | `bug14_largeBinaryBranchAdoptUndoAcrossBoundariesRestoresExactBytesAndChangeType`（**1 MiB−1 / 1 MiB / 1 MiB+1 / 2 MiB / 4 MiB** 五档尺寸、目标 A 内容不同于冻结基准、含 `observeAdoptions` Flow 读取核验，前后 SHA-256 完全一致）、`bug14_failedUndoNeverCorruptsChangeRowOrTargetBytesBeforeHashVerification` |
| **15 (P1)** | 整文件采用 `segmentIndices == null` 使 `targetTextBeforeStrict = ""`，冲突预览 `diffTextLines("", ...)` 左侧恒为空，看不到即将被覆盖的目标原文（RED 实测 `conflictDiff` 只有 `RIGHT_ONLY`） | 预览与合并文本分离：新增 `targetPreviewBaseText`（目标原文严格 UTF-8；二进制给 `采用前目标…大小 B + sha256` 明确摘要行；不存在才为空），`afterPreviewText` 二进制同样给大小+哈希摘要，冲突 `diffPreview` 用二者比较 | `bug15_wholeFileConflictPreviewShowsOriginalTargetContentAndBinarySummary`（文本验证 `LEFT_ONLY` 含原文与 `RIGHT_ONLY` 含新文；二进制验证两侧大小与 SHA 前缀齐全） |
| **16 (P1)** | `chooseSegmentPosition` 开头 `if (expBlockOk && contextMatchesAt(exp)) return exp` 提前返回；当目标分支已在前面插入同样局部锚点结构（如额外 `A\nx\nB`），`exp` 落在前面的同构块上时直接改错章节，根本走不到多候选检查（RED 实测把 `out.success=true` 返回并把章节一的 `x` 改了） | `applySegmentsToTarget` 新增 `targetModifiedFromBase: Boolean = false` 参数；`adopt` 传入「目标采用前哈希 != 冻结基准哈希」。**当目标相对基准已被修改时**：不再信 `exp` 快速返回，先做完整上下文候选扫描——上下文匹配唯一才采用、多处匹配直接判冲突（`lenientAppend=false` 时原文件一字不动）、上下文锚点被改且全文旧块匹配唯一才按块合入，否则拒绝。**目标未偏离基准时保持原有路径完全不变**（4,761 穷举 + 5,000 随机 PBT 全绿证明零回归） | `bug16_repeatedBlocksOnModifiedTargetBranchRefuseAmbiguousWrongChapterMerge`（真实 A/B 分支运行，验证章节一不被误改且目标逐字节不变 + 未修改目标正常合入正向对照） |
| **17 (P1)** | `FileGrepTool` 声明 `MAX_GREP_FILE_BYTES = 256 KiB`，但调用 `ws.readText(rel, 256 KiB)` 内部 `minOf(maxBytes, MAX_READ_BYTES=64 KiB)` 被压回 64 KiB，遇 `truncated` 跳过整文件 → 65–256 KiB 文件全部漏搜（RED 实测 128 KiB 文件返回 0） | `files_grep` 改用 `ws.readBytesIfExists(rel, MAX_GREP_FILE_BYTES.toLong())`（精确 256 KiB 上限，不受预览 64 KiB 限制；超 256 KiB 抛大小异常计入 `skippedFiles`），再做 NUL 字节 + 严格 UTF-8 校验（二进制仍跳过）后按行搜索；普通 `files_read` 预览的 64 KiB 限制保持不变 | `bug17_grepSearchesUpTo256KiBNotCappedAt64KiB`（128 KiB 文件首行与末尾关键词均命中；`V8BossAcceptance` 120 文件定位准确率/召回率仍 100%） |
| **18 (P2)** | 命中后片段 `line.trim().take(120)` 只截行首，关键词在第 800 字符时片段全是 `aaaa…` 不含命中词（RED 实测复现） | 新增 `centeredSnippet(line, matchStart, matchEnd, maxChars)` 以命中区间为中心截取 ≤`maxChars` 片段，只要 `maxChars >= 命中长度` 就保证完整包含命中词，并在不碰到命中字符的前提下加 `…` 省略号；JSON 匹配项新增 `"column"`（1-based 列号，`m.range.first + 1`），字节预算收缩时也按新预算围绕命中点重算片段 | `bug18_grepLongLineSnippetCentersOnMatchAndReportsColumn`（1000 字符行第 801 列命中，片段含关键词且 `column == 801`） |
| **19 (P1)** | ① `declareExpectations` 无条件 `consecutiveFailures = 0` 洗白失败计数；② 熔断指纹 `computeAttemptFingerprint` 把**全部缺失项列表**混在一起算，加一个无关项或另一项补齐后指纹全变，失败两次的项又变成可补缺（RED 实测重声明后 `consecutiveFailures` 从 2 变 0） | 按单个交付项计算 `computeItemFingerprint`（spec provider/model/permission/inputSeed + 该项自身 `relativePath/format/label/conditionJson`），无关项增删不再影响本项指纹；`eligible` 按项过滤（`consecutiveFailures >= 2 && 指纹一致`），提示词只列 `eligible` 未熔断项，`writePathAllowlist` 也只放行 `eligible` 路径；未参与本轮补缺或补缺期间条件被用户改动的项不更新旧计数（事务内 CAS 复核）；配合 Bug 11 的 `declareExpectations` 条件保留规则 | `bug19_retryCircuitBreakerSurvivesUnchangedRedeclareAndUnrelatedItems`（第 3 次 0 模型调用；相同条件重声明后仍熔断 0 调用；新增第二缺失项后仅第二项可补缺且提示词严禁夹带已熔断的 `stubborn.md`） |
| **20 (P1)** | V7.1 legacy 差异无 `oldLines/newLines`，`resolvedNewLines()` 用 `newText.isEmpty()` 推断 0 行，混淆「纯删除 0 行」与「替换为 1 个空行」，尾换行 `newText` 行数也有歧义（RED 实测目标含匹配行时直接把目标行删掉写回） | `applySegmentsToTarget`（直接写回目标的路径）前置歧义守卫：`oldLines == null` 且存在 `newText` 为空/以 `\n` 结尾、`oldText` 为空/以 `\n` 结尾或 `removedCount` 与 `oldText` 行数不符时，返回 `ok=false` 与原 `targetText`，明确提示「历史差异记录缺少精确行数组且存在空行/尾换行行数歧义，已禁止直接写回」，建议改用整文件采用或重跑试做。非歧义 legacy 段仍可正常合入 | `bug20_legacySegmentWithAmbiguousEmptyTextNeverWrittenBackToTarget`（两种歧义 legacy JSON 且目标行可正常匹配的场景均被拒写、目标逐字节不变） |
| **21 (P2)** | `files_read_range` 用 `val eof = hitFileEof \|\| rangeDone`：到达请求的 `endLine` 时 `rangeDone=true` 导致同时返回 `eof=true` 和非空 `nextStartLine`（RED 实测第 5 行返回 `eof=true` 且 `nextStartLine=6`）；且循环先 `readLine` 后检查 limit 导致多预读一行 | 调整循环先检查 `limit`/`endLine` 再 `readLine`，确保 `lastConsumed` 恒等于最后返回行；字节预算不足中断时标记 `stoppedAfterPullWithoutAdd=true`（已拉未返回行仍在下一页，绝不误判 EOF 丢行）；其余提前停止情况用一次 `br.readLine()` 预读探明是否真正到文件尾。统一 **`eof = hitFileEof`（仅文件真实末尾为 true）且 `eof=true` 时 `nextStartLine=null`，否则恒为 `lastConsumed + 1`** | `bug21_readRangeDistinguishesFileEofFromRequestedRangeEnd`（含 5 组边界矩阵验证 `eof == (nextStartLine == null)` 不变量；既有 300 行紧字节预算分页重组无丢行无重行测试保持全绿） |
| **22 (P1)** | `verifyRun` 在事务外读 `spec`/`currentItems`，算完后在事务里直接 `upsertItems(evaluated)` 并用过期 `evaluated.size` 写 `spec.expectedCount`（RED 实测并发写入的新条件被覆盖回 `{}`） | **事务内乐观并发合并（CAS，无互斥锁死锁风险）**：写事务开启后重新读取 `freshSpec` 与 `freshItems`——只遍历当前 DB 中真实存在的行（已删旧行绝不复活）；对 `conditionJson/relativePath/format/label/deliveryChannel/userConfirmedAt/externalOpenedAt` 自快照后发生变化的行或快照后新增的行**当场基于最新行重评 `evaluateItem`**，未变化行仅回写评估结果但保留最新 `consecutiveFailures`/`lastAttemptFingerprint`；`spec` 的 `expectedCount/deliveredCount/statusLabel` 按最终落库行集合计算。补缺结束计数落库块同样加事务内条件复核 | `bug22_verifyRunDoesNotOverwriteConcurrentConditionUpdateOrNewItemAndResurrectDeleted`（50×2 MiB 真实文件制造真实评估窗口，期间并发改条件/插新项/删旧项且断言窗口确实重叠，最终三项与计数全部一致；已另以 64 KiB 流式低内存造数版单独复测通过） |

---

## 三、只读数据完整性自检（评审第七节推荐，已落地）

- **引擎**：`app/src/main/java/com/example/dalyoko/harness/DataIntegrityAudit.kt`（`DataIntegrityAudit(db).runAudit()`）。只使用 `SupportSQLiteDatabase` 的 **SELECT 查询**与 `File.isFile` 存在性判断，**零写库、零写文件、零改偏好**。
- **7 个检查维度**：
  1. `消息树孤立节点与叶指针`（`parentId` 指向不存在消息、会话 `currentLeafId` 不存在或不属于本会话）
  2. `附件本地文件存在性`（`localPath` 非空但文件不存在，附缺失文件名示例）
  3. `文件写前快照可恢复性`（`existedBefore=1` 但 `content IS NULL`）
  4. `预算账本未结算记录`（`RESERVED` 预留与 `PENDING_REVIEW` 待核对数量，`WARN` 级）
  5. `历史任务与运行状态`（`RUNNING/WAITING` run、`RUNNING` 试做分支、`PREPARED` 采用、`PREPARED/PENDING_REVIEW` 文件写操作，`WARN` 级并说明有在跑任务时属正常）
  6. `试做差异记录完整解码`（全部 `trial_file_changes.segmentsJson` 经 `TrialSegmentCodec.decodeOrThrow` 严格解码）
  7. `验收条件完整性`（`conditionJson` 严格校验 + 无对应 `agent_runs` 的孤立 `run_acceptance_specs`）
- **默认只检查与出报告，绝不自动修复**：报告含 `PASS / WARN / ISSUE` 三级严重度、计数、摘要与处理指引；`readOnlyNote` 明示「未修改任何数据库记录或文件」。
- **UI 入口**：`设置` → 底部新增「数据安全与自检」→ **「数据完整性自检（只读）」按钮** → `DataIntegrityAuditDialog` 弹窗自动执行检查并展示 7 项结果卡片，支持「重新只读检查」与「复制报告」（复制纯文本到剪贴板）。界面无任何自动改数据的修复按钮，用户去对应功能页面确认后操作。
- **集成测试验证**：`dataIntegrityAuditReadOnlyDetectsSeededIssuesAndLeavesDataUntouched`（健康基线 7 项全 PASS；在内存库播种覆盖全部 7 类异常后 7 项全部非 PASS 且计数 ≥1；连续运行两次结果完全一致，且播种的孤儿消息、损坏 JSON、损坏差异、RUNNING 行、缺失附件记录与真实附件文件内容**逐项断言未被改动**）与 `dataIntegrityAuditDialogDisplaysReadOnlyReportItems`（真实 Compose 弹窗渲染出消息树、差异、验收报告项与「未修改」只读声明）。

---

## 四、TDD RED 与 GREEN 证据

证据目录：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\v81-2026-12-27\`

1. **修复前 RED**：`v81-red.log`
   - `tests_started=15 failures=15` —— **15 个跨模块集成测试全部红在目标 Bug 行为断言上**（另 2 个新自检测试针对未实现骨架红灯），关键实测失败摘录：
     - Bug 11：`添加外部项绝不能丢失原有关键词：{}`
     - Bug 12：`PDF 格式合格但未验证正文关键词时不得直接判 DELIVERED expected:<[CONTENT_UNVERIFIED]> but was:<[DELIVERED]>`
     - Bug 13：损坏 JSON 被降级后变 `DELIVERED`（`expected:<[INVALID_CONDITION]> but was:<[DELIVERED]>`）
     - Bug 14 尺寸边界：`size=1048577`（1 MiB+1）`分支撤销恢复后哈希校验未通过`（而 `1 MiB-1` 与 `1 MiB` 成功，精确复现 1 MiB 分界）
     - Bug 14 重复行污染：`撤销失败绝不能向 trial_file_changes 插入重复路径的额外行 expected:<1> but was:<2>`
     - Bug 15：`整文件冲突预览必须包含目标原文 LEFT_ONLY 行`（实际只有 `RIGHT_ONLY`）
     - Bug 16：重复 `A\nx\nB` 目标分支被按 `exp=6` 直接改成功（`out.success=true`）
     - Bug 17：128 KiB 文件搜索 `expected:<1> but was:<0>`
     - Bug 18：1000 字符行第 800 字符命中但片段全为 `'aaaa…'` 不含关键词
     - Bug 19：相同条件重声明后 `consecutiveFailures` `expected:<2> but was:<0>`（被清零）
     - Bug 20：歧义 `newText=""` legacy 差异被成功写回目标
     - Bug 21：请求 `endLine=5` 返回 `eof=true` 且 `nextStartLine=6`
     - Bug 22：并发新条件 `CONCURRENT_NEW_KW_ZZ` 被后台 `verifyRun` 覆盖回 `{}`
2. **修复后定向批量 GREEN**：`v81-targeted-green.log`
   - 单次 `am instrument` 批量跑新 2 类 + `V8BossAcceptanceInstrumentedTest`、`V8AcceptanceUiInstrumentedTest`、`TrialV72DataIntegrityInstrumentedTest`、`TrialV71SafetyInstrumentedTest`、`TrialConcurrencyInstrumentedTest`、`V7AcceptanceInstrumentedTest`：
   - **`tests_started=56 failures=0`**（新 15 项 + 既有 41 项强相关回归全部通过）。
   - V8 搜索基准保持 `globPrecision=1.0, globRecall=1.0, grepPrecision=1.0, grepRecall=1.0`；因 grep 匹配项新增 `column` 字段，基准传输字节由 3,494 B 微变为 3,519 B（相对全量读取 263,205 B 仍减少 **98.66%**）；`readRange` 紧字节上限实测最大单页 454 B ≤ 512 B。

---

## 五、最终干净全量验证与内存保护核验

正式与隔离分开串行离线执行，每次清理旧结果目录并核验真实退出码：

1. 正式 JVM `gradlew.bat :app:testDebugUnitTest --offline`
   - 退出码 **0**；**219 项（37 类），0 失败、0 错误、2 跳过**（含 4,761 穷举 + 5,000 随机 + 2,000 冲突 PBT 全部通过，证明未修改基准时的段逻辑零回归）。
2. 隔离全量 `gradlew.bat :app:connectedDebugAndroidTest -PisolatedTest=true --offline`
   - 退出码 **0**；**201 项全部通过（0 失败、0 错误、0 跳过）**（186 + 15 新增）；`DatabaseMigrationTest` **10/10**（Room **v10** 不变）。
3. 正式 Lint `gradlew.bat :app:lintDebug --offline`（按用户要求**未单独打包归档 APK、未安装正式包**）
   - 退出码 **0**；**0 Error、40 Warning、1 Hint**（与基线完全一致，`mutableIntStateOf` 已消除新增 Hint）。

**验证后最终增量透明说明与正式包保护核验**：
- 干净全量 201 项通过后，仅对 `bug22` 测试造数代码做了「字节内容完全相同、改为 64 KiB 流式写入」的低内存重构（消除 6 MB 级临时字符串分配），已在模拟器上单独重跑该测试通过（1/1 通过）；另将自检弹窗 `runTick` 由 `mutableStateOf(0)` 改为 `mutableIntStateOf(0)`（仅消除 Lint Hint，行为不变），随后最终 `lintDebug` 复跑通过上述 `0E/40W/1H`。
- 设备核验（测试期间模拟器退出后曾以 2 GB RAM / 2 核低内存参数重启核验）：正式库实测 `user_version=10`、会话 **26**、消息 **141**、运行记录 **39**、`trial_groups=0`、`trial_adoptions=0`，与测试前完全一致；模拟器上 dalyoko 相关包**只有 `package:com.example.dalyoko`**（`.validation` 与 `.validation.test` 均已卸载）。
- 验证结束后已执行 `adb emu kill` **关闭测试模拟器**把内存还给用户（关闭前确认正式 App 进程未运行、DB 已关闭落盘，模拟器数据分区保留未擦除；未关闭/重启电脑）。
