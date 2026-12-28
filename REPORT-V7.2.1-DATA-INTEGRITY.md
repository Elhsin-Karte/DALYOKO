# DALYOKO V7.2.1 同型缺陷深度排查与修复报告（含 GitHub 常态推送）

- 日期：2026-12-27（北京时间）
- 背景：V7.2（`4330759`）已推送到 GitHub `https://github.com/Elhsin-Karte/DALYOKO`。随后用户指示：① 核实以后每次更新后传 GitHub；② 「顺手看看有没有类似的 debug」——即按 V7.2 暴露出的同源缺陷模式全库排查。
- Room 数据库：**保持 v10**（零表结构变更，`DatabaseMigrationTest` 10/10 通过）。
- 权限与依赖：**未改 `AndroidManifest.xml`、未改 `app/build.gradle.kts`，零新增权限、零新增 Gradle 依赖**。
- 测试边界：全部离线、合成数据、内存 Room 库、假 DAO 与 `x86_64` 模拟器；**未调用真实付费 API、未操作 arm64 物理真机**。

---

## 一、GitHub 推送核实与长期约定

1. 远端核对：`origin` = `https://github.com/Elhsin-Karte/DALYOKO.git`（与用户指定 URL 一致）；GitHub `main` 原 HEAD = `1c83c4a`，本地正好领先 5 个提交（`7f4c754`、`bdc2909`、`32eafc6`、`eefa19a`、`4330759`）。
2. 推送前审计：作者均为 `Elhsin-Karte <Elhsin-Karte@users.noreply.github.com>`，44 个变更文件全为源码/测试/报告，无密钥、无二进制、无 `user.json` 等敏感文件；`origin/main..HEAD` diff 密钥正则扫描 0 命中。
3. 实际推送：已成功快进推送 `1c83c4a..4330759` 到 GitHub `main`（凭据助手 `helper-selector` 非交互自动认证通过，退出码 0，`git ls-remote` 复核远端 SHA 一致）。
4. **常态约定已持久化到记忆**：以后 DALYOKO 每轮更新完成验收并 commit 后，默认直接快进 `git push origin main`（不强推、不入库密钥与构建产物；推送前检查远端祖先关系与敏感信息）。

---

## 二、本轮排查到的同型 Bug（5 组实测红灯 Bug + 2 项并发/取消加固）

全库扫描并人工复核了以下同源模式：损坏 JSON 解码回退空集合再做读-改-写/发送、nullable 内容回退空字节/空串写原件、协程 `catch (Exception)`/`runCatching` 吞取消、多协程并发写同一持久记录无顺序约束、DB 状态与文件/配置写入非原子。排除了大量已有 `CancellationException` 重抛保护的误报（如 `FileSnapshotRollback` 快照写前回读、`TaskCoordinator` 取消收尾等本身健康的代码）。

### 1. 自定义服务商与价目规则在 JSON 损坏时被「读改写」整组清空（Bug 10 同型扩大版）

- **根因**：`SettingsStore` 的 `decodeCustom`/`decodePriceRules` 在 JSON 非空但解析失败时返回 `emptyList()`。而 `setDefaultModel`（切默认模型）、`upsertProviderProfile`、`deleteProviderProfile`、`upsertCustomPriceRule`、`deleteCustomPriceRule` 共 **5 处写库修改**都在 `dataStore.edit` 中用它做读-改-写再 `encodeToString` 写回。一旦存储串损坏，哪怕只是改个模型或删一条规则，都会把整组配置写回成 `[]`（仅剩 1 条）造成**不可恢复的配置清空**。
- **修复**（`SettingsStore.kt:99,339`）：新增 `decodePriceRulesForWrite` / `decodeCustomForWrite` 严格解码——`raw == null`（键不存在）才是合法空表；非空串解析失败或空白串一律抛 `IllegalArgumentException` 中止 `dataStore.edit`，**原字符串逐字保留、绝不写回**。只读展示 Flow 保持原样避免设置页崩溃循环。
- **UI 防崩兜底**：`SettingsViewModel.setDefaultModel`（`SettingsViewModel.kt:24`）与用量页单价删除按钮（`UsageLedgerSection.kt:168`）原本裸 `scope.launch` 未捕获异常，现补 `try/catch` + Toast 提示原因；其余调用点（`ChatViewModel.operate`、`ApiSettingsSection` 保存/删除）原本已有 `try/catch` 复核确认安全。

### 2. 队列/定时快照附件清单损坏时被当成「0 附件」照常放行并发送（Bug 10 + Bug 01 混合型）

- **根因**：`decodeAttachmentStamps` 对损坏 JSON 返回 `emptyList()`。`SendSnapshotManager.validate`（准入校验）遍历空列表不做任何附件存在性/哈希校验直接通过；`buildPlanForSnapshot` 把空列表转成空 `drafts` 传给 `planTurn` → **用户排队/定时发送的消息带着附件入队，附件清单一旦损坏就被静默剥掉全部附件发出去**，模型收不到文件。
- **修复**：新增 `decodeAttachmentStampsOrThrow`（`SendSnapshotCodec.kt:42`，非空白字符串且严格解析为 `List<AttachmentStamp>`）；`validate` 捕获解析异常后返回明确原因 `"附件清单数据损坏，已暂停发送以防漏发附件…"`（走既有 PAUSED 暂停逻辑），`buildPlanForSnapshot`（`SendSnapshotManager.kt:258`）同样使用严格解码直接拒绝构建漏附件的计划。纯 UI 队列列表展示仍保留宽松解码不影响打开界面。

### 3. 历史消息 `toolCallsJson` 损坏被静默剥掉工具调用并丢弃全部 TOOL 结果（Bug 10 同型）

- **根因**：`TurnPlan.toRequestMessages` 经 `toAgentMessage()` 调用宽松的 `decodeToolCalls`（失败返回 `emptyList()`），随后 `withStrictToolPairing()` 因 `pending` 中没有该助手工具调用 ID，把紧随其后的 `TOOL` 结果消息**全部静默丢弃**，将残缺的工具上下文（或空 content 且无 tool_calls 的助手消息）发给模型，造成上下文错乱或 API 400。
- **修复**：新增 `decodeToolCallsStrict`（`MessageMappers.kt:22`），`TurnPlan.toRequestMessages`（`TurnPlan.kt:173`）对选入上下文且非空白的 `toolCallsJson` 严格解析，失败抛出明确 `IllegalArgumentException`（指明消息前 8 位与「工具调用记录损坏」），由发送链路既有 `catch (e: Exception)` 捕获展示错误并保留用户草稿，绝不带残缺工具历史出网。非任务模式本就跳过工具消息的原有逻辑不变。

### 4. 文件回滚遇到缺失原始字节快照写 0 字节覆盖原文件，且写后未验哈希就标「已回滚」（Bug 01 + Bug 09 同型）

- **根因**：`FileRollbackManager.rollback` 在 `snapshot.existedBefore == true` 时执行 `ws.restoreBytes(canonical, snapshot.content ?: ByteArray(0))`——若快照行 `content` 为 `null`（BLOB 缺失/损坏），会把 **0 字节空内容直接覆盖用户当前原文件**并计入成功、标 `ROLLED_BACK`；正常恢复路径写回后也未复核文件哈希是否等于 `preImageHash`。`restoreAsCopy` 同样会把 `null` 内容落成 0 字节假副本。
- **修复**（`FileSnapshotRollback.kt:437–448,511`）：`existedBefore && content == null` 直接抛 `IOException` 走逐路径失败记录（保留原文件、`rolledBackAt` 保持 `null`、计入 `errors`）；`restoreBytes` 后立刻回读字节校验 SHA-256 == `preImageHash` 才允许计入成功并在事务里标 `ROLLED_BACK`；`restoreAsCopy` 同样拒绝缺失原始字节。

### 5. 持久草稿恢复与落盘三重竞态（丢草稿/跨版本混拼/旧值覆盖新值）

代码位置：`ChatViewModel.kt:47–49,230–267`。

- **问题 a（未恢复完就落盘空草稿删库）**：初始 `draft=""`、`staged=emptyList()`，`combine(draft, staged).debounce(250)` 在初始恢复未完成时（冷启动/IO 繁忙超过 250ms）就会把 `("", emptyList())` 送进 `PersistentDraftStore.save`，后者对「空白且无暂存」执行 `dao.delete(conversationId)` **删掉磁盘草稿行**；随后慢速 `load` 读到已删除行导致草稿永久丢失（本轮用慢查询假 DAO 100% 复现）。
- **问题 b（两次查库跨版本混拼）**：原代码先 `load()` 查一次库拿文本，再 `loadStaged()` 二次查库拿 `stagedJson` 对应的附件，两次读之间用户编辑落盘就会拼出「旧文本 + 新附件」的杂交草稿；且 `draft.value = saved.text` 与 `staged.value = restoredStaged` 之间夹着一次 `withContext(IO)` 挂起，防抖器能观察到半恢复中间态。
- **问题 c（`flushDraftToDisk` 乱序覆盖）**：每次 flush 都在 `appScope`（`Dispatchers.IO` 多线程池）上独立 `launch(NonCancellable)`，先调用的慢写后完成就把后写入的新草稿覆盖回旧内容（本轮 RED 实测：期望 `"NEW_FAST"`，实际落库 `"OLD_SLOW"`）。
- **修复**：
  - **单次快照读 + 同源解析**：只调一次 `draftStore.load()` 拿整行 `PersistentDraftEntity`，直接用该行 `stagedJson` 经 `PersistentDraftStore.deserializeStaged` 解析附件，文本与附件 100% 同源（测试中 `dao.get` 调用次数严格断言 == 1）。
  - **恢复完成门控**：`draftRestoreDone`（`MutableStateFlow`）在初始读取与恢复赋值完成后才置 `true`；落盘收集器先 `draftRestoreDone.first { it }` 再订阅 `combine(...).debounce(250)`，绝不在加载完成前写盘。恢复文本与附件的两次赋值在同一 Main 协程内**无任何挂起**连续完成，不暴露半恢复中间态。
  - **全写路径串行 FIFO + 不可取消收尾**：`draftSaveMutex` 统一串行化防抖保存与 `flushDraftToDisk`；flush 使用 `CoroutineStart.UNDISPATCHED` 在调用线程（Main）同步进入公平 `Mutex` 排队（排队顺序 == 用户/生命周期调用顺序），拿到锁后在 `NonCancellable + Dispatchers.IO` 内完成落盘，彻底消除乱序覆盖且 `onCleared` 取消作用域也不会打断正在写的草稿。

### 6. 试做运行前准备阶段取消被吞成 `FAILED`（取消卫生加固）

- **位置**：`TrialManager.kt:450` 外层准备块 `try { ... db.conversationDao().get(...) ... } catch (e: Exception)` 没有先接 `CancellationException`，准备阶段协程被取消时会被吞掉并把分支误标为失败原因（`e.message` 为 null 时显示「试做运行前准备失败」）。
- **修复**：补 `catch (c: CancellationException) { cancelled = true }`，与内层执行块取消处理完全一致，进入既有 `NonCancellable` 的 `finalizeAttempt` 标取消态并清理临时沙盒，不留 `RUNNING` 残留也不误标运行异常。

---

## 三、TDD RED 与 GREEN 证据

1. **纯测试注入缝（零行为变更）**：先只给 `ChatViewModel` 加默认 `null` 的 `draftStoreOverride`（默认仍取 `container.persistentDraftStore`），并把 `SettingsStore` 的 DataStore 扩展属性改 `internal` 供同模块测试注入损坏串（使用同一单例 DataStore，不开第二个实例）。
2. **修复前 RED**：`app/build/manual/overnight-2026-12-25/similar-debug-2026-12-27/similar-red.log`
   - `tests_started=8 failures=8` —— **8 个新增测试 8/8 全部确定性断言红灯**：
     - `draftFlushOlderSlowWriteCannotOverwriteNewerDraftOutOfOrder`：`expected:<[NEW_FAST]> but was:<[OLD_SLOW]>`
     - `draftSlowRestoreNeverDeletedByInitialEmptyDebounceSave`：`AssertionError: 初始空草稿防抖落盘绝不能删除磁盘草稿`
     - `draftRestoreUsesSingleSnapshotNeverMixesTextAndAttachmentsFromDifferentVersions`：`expected:<1> but was:<2>`（查了两次库）
     - `settingsCorruptProfilesNeverOverwrittenByModelChangeUpsertOrDelete`：`底层配置 JSON 损坏时 setDefaultModel 必须拒绝静默重写`
     - `settingsCorruptPriceRulesNeverOverwrittenByUpsertOrDelete`：`价目规则 JSON 损坏时新增必须中止而不是覆盖为单条`
     - `sendSnapshotCorruptAttachmentManifestBlocksValidateAndBuildPlan`：`附件清单损坏 ({not-json) 绝不能通过准入校验当成无附件消息发送`
     - `turnPlanCorruptToolCallsJsonRefusesInsteadOfDroppingToolResults`：`toolCallsJson 损坏时绝不能解码成空 toolCalls 再丢弃后续 TOOL 结果发送`
     - `rollbackMissingPreImageBytesNeverTruncatesOriginalFile`：`expected:<[CURRENT_GOOD_BYTES]> but was:<[]>`（原文件被写成 0 字节）
   - 测试方法均含**正向对照组**（合法配置/合法附件清单/合法 `toolCallsJson`/完好快照）与 `finally` 现场恢复（DataStore 原快照恢复、内存库关闭、临时文件清理），不会污染同进程后续测试。
3. **修复后定向批量 GREEN**：`similar-debug-2026-12-27/similar-targeted-green.log`（`devkit.py` 单次 `am instrument` 批量执行新类 + 7 个强相关回归类）
   - `tests_started=46 failures=0` —— 新 8 项 + 既有快照/队列/可靠回滚/文件回滚/三轮修复/V7.2 数据完整性/试做并发共 38 项回归**全部通过**。

---

## 四、最终干净全量验证（基于最终提交源码，正式与隔离分开三次串行离线调用）

每次执行前清理对应旧测试结果目录，核验真实退出码并解析 XML：

1. 正式 JVM：`gradlew.bat :app:testDebugUnitTest --offline`
   - 退出码 **0**；**219 项测试（37 类），0 失败、0 错误、2 项既有条件跳过**。
2. 隔离设备仪器测试：`gradlew.bat :app:connectedDebugAndroidTest -PisolatedTest=true --offline`
   - 退出码 **0**；干净全量 **186 项全部通过（0 失败、0 错误、0 跳过）**（178 + 8 新增）；`DatabaseMigrationTest` **10/10**。
   - 设备：Pixel 7 API 36 模拟器（Android 16，**x86_64**）。
3. 正式 Lint 与打包：`gradlew.bat :app:lintDebug :app:assembleDebug --offline`
   - 退出码 **0**；Lint **0 Error、40 Warning、1 Hint**（与基线一致）。

三次日志归档：`app/build/manual/overnight-2026-12-25/similar-debug-2026-12-27/final-1-jvm.log`、`final-2-isolated.log`、`final-3-lint-assemble.log`。

---

## 五、正式 APK 交付与装机核验

- 包名：`com.example.dalyoko`（正式包，`aapt dump badging` 已核验；Room **v10**）
- 归档路径：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v7.2.1-room10.apk`
- 大小：**24,192,347 字节**（约 23.07 MiB）
- SHA-256：**`5d36ebf1e75ee0c092744a77ea21820ef1006eb5c5be06bbd38dec1afe3b2161`**
- 已通过 `adb install -r` 覆盖安装到模拟器正式包（未卸载、未清数据），设备 `base.apk` SHA-256 与归档完全一致。
- 装机后正式数据库：`user_version=10`、`conversations=26`、`messages=141`、`agent_runs=39`、`trial_groups=0`、`trial_adoptions=0`（零变化）。
- 模拟器上 dalyoko 相关包**仅剩 `package:com.example.dalyoko`**（隔离包及测试壳均已卸载）。

> 提醒：本包为 Room v10，安装后**不可直接覆盖降级回 Room v9/v8 旧包**。代理只操作了模拟器，未在你的物理手机上操作。
