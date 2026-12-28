# DALYOKO V7.2 试做数据完整性修复与差异性质测试报告

- 日期：2026-12-27（北京时间）
- 基线：在本地已完成的 V7.1、三轮 Debug/性能优化与老大 V8（`eefa19a`）之上实施 **V7.2 稳定性修复**
- Room 数据库：**保持 v10**（仅新增 `@Query` 查询方法与复用既有 `status`/`changeType` 文本列，不改表结构；`DatabaseMigrationTest` 10/10 通过）
- 权限与依赖：**未改 `AndroidManifest.xml`、未改 `app/build.gradle.kts`，零新增权限、零新增 Gradle 依赖**
- 测试边界：全程离线，使用合成数据、离线演示模式、JVM 测试与 `x86_64` 模拟器（Pixel 7 API 36 / Android 16）。**未调用真实付费 API、未操作 arm64 物理真机、未 push 到 GitHub**。

---

## 一、评审 10 项 Bug 与自测追加 2 项 Bug 的逐项闭环

| 编号 | 问题与危害 | 根因 | 修复方案与位置 | 复现/回归测试方法 |
| --- | --- | --- | --- | --- |
| **01** | 来源内容解析失败返回 `null` 后被 `orEmpty()` 当成空字符串写入，**把原件清空** | `adopt` 对 `sourceBytes` 使用 `orEmpty()` 兜底 | `TrialManager.kt:934`：来源文件内容解析失败（`sourceBytes == null`）一律拒绝采用并返回 `success=false`，绝不执行文件写入；删除/新建语义显式区分 | `bug01_nullSourceContentNeverWritesEmptyToOriginal` |
| **02** | 重复文本定位错误（`if (...) firstIdx else firstIdx`），改到第一处相同文本 | `applySegmentsToTarget` 用 `indexOf` 子串/文本查找且两分支返回同一索引 | `TrialSegments.kt:203,234`：改为**行块列表 + 上下文锚点 + 期望行号偏移**三级定位；优先校验 `baseStartLine + offsetShift` 处的行块与锚点，多解歧义时返回冲突而非乱猜 | `reviewerExplicitCasesBug02ToBug06AndAmbiguity` + 穷举/随机 PBT |
| **03** | 子串误匹配（`abc\nb`、`total_count` 中的 `count`） | 按字符子串匹配而非整行比较 | `TrialSegments.kt:234`：所有匹配严格以行为最小单位（`subList == oldLines`、锚点整行相等），绝不跨行或子串匹配 | `reviewerExplicitCasesBug02ToBug06AndAmbiguity` |
| **04** | 空行丢失（`newText.isEmpty()` 被当成 0 行）与末尾换行丢失 | 用 `if (newText.isEmpty()) emptyList()` 切行，混淆了「1 个空行 `listOf("")`」与「0 行 `emptyList()`」 | `ChangeSegment` 新增非空语义的 `oldLines`/`newLines`（`String.split('\n')` 对非空串天然保留尾部空串与空行，配 `joinToString("\n")` 严格双射，`\r` 亦原样保留在行内）；`anchorBeforeLine`/`anchorAfterLine` 用 `String?` 区分 `""`（空行锚点）与 `null`（文件头/EOF 边界） | `exhaustiveSmallAlphabetRoundTripAndApplyToBaseExact`、`randomizedSeededStringsRoundTripExact` |
| **05** | 删除一行后残留空行 | 删除时用替换文本拼接换行而非整行移除切片 | `TrialSegments.kt:172`：`applyAllSegments` 与 `applySegmentsToTarget` 统一按行列表切片替换（`removeRange(start, start+oldL.size)` 后插入 `newL`），删除行连同该行换行一并消除 | 穷举 PBT（含空行字母表 `A`/`B`/`""`）+ `reviewerExplicitCasesBug02ToBug06AndAmbiguity` |
| **06** | 文件开头插入失败或落点错位 | 缺少文件起始（`anchorBefore == null`）的边界判定与期望行号优先逻辑 | `chooseSegmentPosition`：v2 段严格校验 `anchorBeforeLine == null -> p == 0`、`anchorAfterLine == null -> p + oldL.size == working.size`，并按 `offsetShift` 修正前序段插入/删除带来的行号位移 | `reviewerExplicitCasesBug02ToBug06AndAmbiguity` + 穷举 PBT |
| **07** | 目标分支 `RUNNING` 时仍可被合入写入；`adopt`/`undoAdoption` 与 `executeBranch` 并发抢同一分支 | `adopt`/`undoAdoption` 只拿全局 `adoptMutex`，不检查目标分支 `RUNNING`，也不与分支执行锁互斥 | `adopt`/`undoAdoption` 同时持有 `adoptMutex` 与按 ID 排序的分支锁 `withBranchLocks(source + target)`（避免死锁），并双重拒绝来源/目标分支处于 `RUNNING` 的操作 | `bug07_adoptRefusesRunningTargetAndSerializesWithExecuteOnSameBranch` |
| **08** | 二进制文件（如 `.docx`/ZIP）经 `String(bytes, UTF_8)` 有损转换后损坏 | 试做收尾和读取分支文件统一按 UTF-8 解码，非法字节被替换成 `U+FFFD` | `TrialFormatChecks.isUtf8Text`（无 NUL 且严格 UTF-8 解码通过才视为文本，`TrialSegments.kt:295`）；二进制标记 `BINARY_MODIFIED`/`BINARY_CREATED`、`segmentsJson="[]"`，原始字节保存在分支持久快照，整文件采用直接写原始 `ByteArray`、按段采用明确拒绝、对比页显示二进制提示与校验警告；分支目标撤销恢复原始 `preBytes` | `bug08_binaryDocxZipBytesPreservedWholeAdoptUndoAndPartialRefused` |
| **09** | 先写文件后写撤销记录，进程崩溃/异常后**文件已改但无撤销凭据** | 文件写入与 `trial_adoptions` 记录落库顺序颠倒、无中间态 | 原子采用事务：先 upsert `PREPARED`（含原始 `preBytes` 备份，分支目标 ≤1 MiB 控制 CursorWindow 体积）→ 写文件并回读校验哈希 == `postHash` → 置 `ACTIVE`；异常或取消（`CancellationException` 重抛）在 `NonCancellable` 中回滚并标记 `UNDONE`（回滚未确认则标 `RESULT_REVIEW` 绝不强盖）；启动 `recoverOnStartup()`（`TrialManager.kt:1293`）按当前文件哈希对账：`postHash`→`ACTIVE`、`preHash`→`UNDONE`、不一致或读取失败→`RESULT_REVIEW`（保留人工核对入口，不自动覆盖文件） | `bug09_adoptionRecordPersistedBeforeFileWriteAndStartupRecoversPreparedCrash`（含写前/写后钩子模拟崩溃恢复） |
| **10** | `decode` 损坏 JSON 时 `getOrDefault(emptyList())` 静默返回空列表，被当成「合法新建空文件」写回 | 反序列化吞掉所有解析异常 | `TrialSegmentCodec.decode`（`TrialSegments.kt:38`）严格校验：非数组/空白/负数索引或行数/`oldLines` 长度与 `removedCount` 不符/`oldLines` 非空而 `newLines` 缺失一律抛 `IllegalArgumentException`；`adopt` 用 `decodeOrThrow`，`buildCompareReport` 将损坏差异标为 `LEVEL_FAIL` 且绝不按空修改处理；撤销回退分支同样先校验 `preHunksJson` 可解析再恢复 | `strictDecodeRejectsCorruptJsonAndApplyAllRejectsCorruptedRows`、`bug10_corruptSegmentsJsonRejectedAndNeverCreatesEmptyFile` |
| **追加 11**（真机走查发现） | 采用/撤销后 DB 已是 `ACTIVE`/`UNDONE`，但界面一直停在旧状态或 `PREPARED` | `TrialAdoptionEntity` 自定义 `equals` 只比较 `id`，Compose `collectAsState` 的 `distinctUntilChanged` 把状态变化整个吞掉 | 删除 `TrialAdoptionEntity` 的自定义 `equals`/`hashCode`，恢复 data class 全字段相等（Room schema 不变）；UI 同步支持 `PREPARED`/`RESULT_REVIEW` 状态文案（`TrialStudioScreen.kt:465`） | `adoptionFlowStatusUpdatesAreNotSuppressedByEntityEquals`（先 RED：`实际序列：[PREPARED]`，后 GREEN）；真实 UI 走查实测状态秒级刷新 |
| **追加 12**（截图取证发现） | 采用/撤销触发 Flow 重算时界面闪回全屏加载圈，旧结果被 `null` 覆盖 | `TrialStudioScreen.kt:226` 的 `produceState` 用 `runCatching{...}.getOrNull()` 把协程取消异常 `CancellationException` 吞成 `null` 赋给 `value` | 显式 `catch (ce: CancellationException) { throw ce }`，其余异常保留上一份已加载报告继续显示，不闪空白加载页 | 隔离包真实 UI 走查 `03`/`04` 连续 3 帧 XML 无加载指示且状态一致 |

### 其他加固点（与 01 同源）
- **读取失败 ≠ 文件不存在**：`adopt` 读取基准/目标现有字节时显式捕获 IO 异常并拒绝操作，不再把「读取抛异常」当成「目标原本不存在（可安全新建）」，避免覆盖真实存在但暂时不可读的文件（测试 `workspaceReadFailureIsNotTreatedAsMissingFileOnAdopt` 修复前 RED 复现了直接覆盖写抛错/误判路径，修复后干净拒绝且不改动原文件）。
- **分支目标撤销逐字节精确**：`restoreBranchToPre`（`TrialManager.kt:1173`）优先用 `preBytes` 原始字节写回并核对 `preHash`，文本回退亦先严格解析 `preHunksJson` 再重建，重复文本行场景同样逐字节还原（`branchTargetAdoptAndUndoRestoresExactBytesEvenWithDuplicates`）。
- **冲突未确认绝不动原件**：按段采用遇到多处匹配/上下文不符且 `confirmConflict=false` 时返回 `ok=false`、原样返回 `targetText` 且不写盘；只有用户显式确认冲突追加（`confirmConflict=true` / `lenientAppend=true`）才走追加路径。

---

## 二、TDD RED 证据（先红灯复现，再写修复）

所有证据日志归档于本机 `app/build/manual/overnight-2026-12-25/v72-2026-12-27/`（不纳入 Git）：

1. **JVM 差异性质测试 RED**：`jvm-red.log`
   - 结果：`218 tests completed, 5 failed, 2 skipped`（5 个新增性质测试方法全红：穷举往返、固定种子随机往返、Bug02–06 显式用例、损坏 JSON 严格拒绝、空选择/撤销恢复性质）。
2. **设备数据完整性 RED**：`v72-red-inst.log`（隔离包 `am instrument` 定向执行 `TrialV72DataIntegrityInstrumentedTest`）
   - 结果：**7 项 `[FAIL]`**，覆盖 Bug 01、08、09、10，以及分支撤销字节不一致、工作区读取异常被误判、目标 RUNNING 合入。
3. **UI 状态流被吞 RED**：`red-equals-suppress.log`
   - `adoptionFlowStatusUpdatesAreNotSuppressedByEntityEquals` 断言失败：`distinctUntilChanged 不应吞掉 ACTIVE/UNDONE 状态更新，实际序列：[PREPARED]`。

修复后上述测试连同既有回归全部转绿。随机性质测试在开发中还**主动抓到了一个真实边界崩溃**（`oldL.size > working.size` 时 `subList` 越界抛 `IndexOutOfBoundsException`），已补边界保护（`TrialSegments.kt` `expBlockOk` 越界短路）并纳入回归。

---

## 三、差异与序列化性质测试（Property-Based Testing）

新增 `app/src/test/java/com/example/dalyoko/harness/trial/TrialSegmentPropertyTest.kt`（6 个测试方法，总耗时约 **0.27 s**）：

| 测试方法 | 性质 / 不变量 | 样本规模与结果 |
| --- | --- | --- |
| `exhaustiveSmallAlphabetRoundTripAndApplyToBaseExact` | `applyAllSegments(a, computeSegments(a,b)) == b`；经 `decode(encode(segs))` 后仍严格等于 `b`；`applySegmentsToTarget(a, segs)` 全部成功且结果 `== b` | 字母表 `{"A","B",""}` 生成长度 1–3 的串并组合尾部换行 + 边界样例，**4,761 对 (`PBT_TOTAL=4761`) 穷举样本，0 错误** |
| `randomizedSeededStringsRoundTripExact` | 同上三项严格相等性质（含 `""`、中文、`\r`、重复词 `x`、尾换行随机组合） | 固定种子 `20261227` **5,000 对随机文本，0 失败**（可确定性重放） |
| `conflictWithoutConfirmationNeverMutatesTargetBytes` | 对任意目标 `target`，只要 `applySegmentsToTarget(target, segs, lenientAppend=false)` 返回 `!ok`，必有 `res.text` 与 `target` **逐字完全一致** | 固定种子 `998877` **2,000 对随机 (base, next, target) 三元组，全部满足** |
| `reviewerExplicitCasesBug02ToBug06AndAmbiguity` | Bug 02–06 评审原始示例、多解歧义拒绝猜测、空行与末尾换行精确保留 | 全部通过 |
| `strictDecodeRejectsCorruptJsonAndApplyAllRejectsCorruptedRows` | 损坏 JSON/越界行数/长度不符 JSON 必须抛异常；篡改后的段在 `applyAllSegments` 中拒绝静默错配 | 全部通过 |
| `propertiesEmptySelectionKeepsOriginalAndApplyThenUndoRestores` | 空选择恒返回原文；先在基准应用全部段再逆向回滚恢复原基准字节/字符 | 全部通过 |

评审建议的 5 类不变量（往返一致、序列化往返、撤销逐字节恢复、损坏输入原样不动、冲突未确认不改原件）均已覆盖。

---

## 四、最终干净全量验证（基于最终源码，正式与隔离分开三次串行离线调用）

每次执行前删除对应旧测试结果目录，校验 Gradle **真实退出码为 0** 并解析 JUnit XML：

1. 正式 JVM：`gradlew.bat :app:testDebugUnitTest --offline`
   - **退出码 0**；**219 项测试（37 个测试类），0 失败、0 错误、2 项既有条件跳过**。
2. 隔离设备仪器测试（单独构建，不串正式任务）：`gradlew.bat :app:connectedDebugAndroidTest -PisolatedTest=true --offline`
   - **退出码 0**；**178 项测试全部通过（0 失败、0 错误、0 跳过）**（较 V8 的 170 项净增 8 项数据完整性测试）。
   - `DatabaseMigrationTest` **10/10 通过**，确认 Room 仍为 **v10**、v9→v10 等迁移链完整无损。
   - 设备：**Pixel 7 API 36 模拟器（Android 16，x86_64，`emulator-5554`）**。
3. 正式 Lint 与打包（不带 `isolatedTest`）：`gradlew.bat :app:lintDebug :app:assembleDebug --offline`
   - **退出码 0**；Lint **0 Error、40 Warning、1 Hint**（与 V8 基线完全一致，V7.2 修改文件 0 告警）。

最终三次日志已覆盖归档至 `app/build/manual/overnight-2026-12-25/v72-2026-12-27/final-1-jvm.log`、`final-2-isolated.log`、`final-3-lint-assemble.log`。

---

## 五、正式 APK 交付与装机核验

- 包名：`com.example.dalyoko`（正式包，`aapt dump badging` 已核验）
- 归档路径：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v7.2-room10.apk`
- 文件大小：**24,175,963 字节**（约 23.05 MiB）
- SHA-256：**`96e72bb3daeff74eb85560777fbbf0277ce8e271bb6f84410b3bb146c38b6d27`**
- 安装方式：`adb install -r`（覆盖安装，**未卸载、未清除正式包数据**），设备内 `base.apk` 实测 SHA-256 与归档 APK **完全一致**。
- 装机后正式数据库核验：`user_version=10`、`conversations=26`、`messages=141`、`agent_runs=39`、`trial_groups=0`、`trial_adoptions=0` —— 与安装前完全一致。
- 隔离测试包清理：最终设备上 `pm list packages` 含 dalyoko 的项**仅有 `package:com.example.dalyoko`**（`.validation` 与 `.validation.test` 均已卸载）。

> **降级提醒**：本包为 Room **v10**。已从 Room v9 升到 v10 的设备**不能直接覆盖安装回 Room v9/v8 旧包**（Android 禁止数据库版本降级）。

---

## 六、界面截图证据（隔离包离线演示真实操作）

目录：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\v72-2026-12-27\screenshots\`

1. `01-v72-trial-overview.png`：A/B 双分支并行运行完成总览。
2. `02-v72-files-diff-tab.png`：文件差异页，展示差异段勾选与整文件/纯整文件入口。
3. `03-v72-adopt-active.png`：采用成功后实时显示绿色 **`已采用`** 与 **`撤销采用`** 按钮（无加载圈残留）。
4. `04-v72-undo-restored-status.png`：点击撤销后实时显示灰色 **`已撤销（逐字节恢复）`**，`撤销采用` 按钮同步隐藏（验证追加 Bug 11 修复在真实 Compose UI 中生效）。

---

## 七、安全边界与原件备份建议

- 评审建议「随时保留独立原件备份」完全赞同，本次 V7.2 已从机制上落实多层防护：
  1. 任何解析失败、来源内容缺失、JSON 损坏、读取异常都在**写盘前**拒绝，绝不把异常等同于空内容。
  2. 写盘前先在数据库持久化 `PREPARED` + 原始字节备份 `preBytes` + 前后哈希，崩溃后启动自动对账，结果不明时停在 `RESULT_REVIEW` 由人核对而非擅自覆盖。
  3. 冲突未确认不改原件；二进制原字节整存整取；撤销前校验当前哈希仍等于采用后哈希（若用户采用后又手动改过文件则拒绝盲撤并提示冲突）。
- 同时仍建议：重要工作区文件在 App 外也保留独立副本或版本管理，避免外部极端断电叠加存储介质故障等不可控风险。
- 本报告不包含真实 DSH 接入、付费对照评测、Linux 打包、跨应用控屏、插件市场或多代理扩张（均按老大任务书要求暂缓或未授权）。
