# DALYOKO 自驱持续 Debug 分支验证记录（`debug/continuous-audit`，不并入已冻结评阅 `main`）

生成时间：2027-01-01 22:08:36（北京时间 UTC+8）

## 1. 分支与冻结边界（重要）

- **课程评阅 `main` 保持冻结不变**：评阅 `FINAL_SHA` = `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd`（第七轮 N85–N105 + T61–T82 修复后纯文档冻结提交，干净验证代码提交 `6dd0ec7d35af31ed7a92ff2c4a5eb8469b7e945a`，最终干净全量 124/124 类首轮通过）。本自驱 debug 分支从该冻结点分出，所有自驱修复提交**只推送到 `debug/continuous-audit`**，脚本在每次提交/推送前后均用认证 REST 断言 GitHub 远端 `main` 仍为 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd`。
- **Room v11 与依赖零变更**：每个修复提交在推送前均断言相对冻结点的 `AcceptanceEntities.kt`、`AppDatabase.kt`、`Entities.kt`、`V6Entities.kt`、`V7Entities.kt`、`TrialV9Entities.kt`、`app/build.gradle.kts` 与 `app/schemas` **零 diff**（Room v11 表/列/索引/identityHash 不变），零新增 Gradle 依赖。
- **测试安全边界**：自动化测试全程只操作隔离包 `com.example.dalyoko.validation`（每类前 `pm clear` 并断言 `Success`）或宿主 JVM 单元测试；未调用任何真实付费模型 API、未读取用户 API Key、未安装或清除正式包 `com.example.dalyoko` 数据、未发 GitHub Release。
- **是否合回 `main`**：由用户醒来后拍板。若用户决定将本分支修复并入 `main`，须从合并后代码重新做干净无缓存全量、重新纯文档冻结新 `FINAL_SHA` 并刷新课程报告封面 SHA，不能直接沿用 `2dca0b71`。

## 2. 已 TDD 修复并推送的 4 个真实缺陷（C1–C4）

| 波次 | 缺陷 | 分支提交 SHA | 正式 RED（先红后绿） | 锁定测试文件 SHA-256（RED 与分支 HEAD 实测一致） | 修复后回归 |
| --- | --- | --- | --- | --- | --- |
| C1 | PersistentTaskJobService 停止/销毁时迟回调 jobFinished 与未取消 work | `aa3466f65343a82448c3146dee19a3a2419e7466` | 3 项中 2 项目标方法断言失败、错误 0（纯 AssertionError 族），正对照通过 | 9d97193d5f7f04611636a09fc09f4fe8ebdb65972d1e0351ddbc0e24bc2d52af | JVM 394 项（0F/0E/2 跳过，79 套件）、Lint 0 Error |
| C2 | DocxCodec 以模板导出 Word 时超链接 Relationship Id 重复与旧链接残留 | `4d5b18245fc585a9b1fce12704e7346eefabbbca` | 3 项中 2 项目标方法断言失败、错误 0（纯 AssertionError 族），正对照通过 | 580f742ad2da0d0f1092f6081fd8c77cc3902cd6b93130037fe0f2e21d9975fc | JVM 397 项（0F/0E/2 跳过，80 套件）、Lint 0 Error |
| C3 | Markdown 美元价格区间（$100 到 $200）被误吞为行内 LaTeX | `8060ad5bde97f43b44352b8954f96c4db156320e` | 3 项中 2 项目标方法断言失败、错误 0（纯 AssertionError 族），正对照通过 | 2b34cd3066a22a47f981e4ca6112fa7dda934c5639dc028c96efdcc36ea064a6 | JVM 400 项（0F/0E/2 跳过，81 套件）、Lint 0 Error |
| C4 | 工具参数 Schema integer 误拒 3.0/1e2 与 enum 数值 1.0 不等 | `8aedcda6713a272cfef0b7e2d2026290fb34c595` | 3 项中 2 项目标方法断言失败、错误 0（纯 AssertionError 族），正对照通过 | b7cc55241d914d970dd43d1ec3b4e202ace469bdbbfba852796a38ed9e0dc2a0 | JVM 403 项（0F/0E/2 跳过，82 套件）、Lint 0 Error |

### 各波次修复内容、根因与原始证据位置

1. **C1（提交 `aa3466f65343a82448c3146dee19a3a2419e7466`）**
   - 根因：`PersistentTaskJobService` 原实现 `onStopJob` 直接返回 `false` 却不取消正在运行的后台协程，协程 `finally` 无条件调用 `jobFinished(params, false)`；`onDestroy` 取消 `serviceScope` 时 `finally` 同样对已停止/销毁 job 再调 `jobFinished`。违反 Android `JobService` 约定（已停止的 job 不应再回调 `jobFinished`，且系统停止后工作仍继续跑）。
   - 修复：把生命周期登记抽取为纯 Kotlin `JobServiceRunRegistry`（`start`/`stop`/`destroy` 用 `AtomicBoolean` CAS 保证每个启动的 run 至多回调一次 `jobFinished` 且绝不晚于 `stop`/`destroy` 回调；`stop` 标记完成并取消 work；`onStopJob` 仍返回 `false` 保持不重排策略）。RED 阶段该类初版复刻旧逻辑并接入 `PersistentTaskJobService`，外部行为等价。
   - 证据：目标方法 `c1_stopJobThenLateWorkCompletionMustNotCallJobFinished`、`c1_destroyDuringWorkMustNotCallJobFinishedAfterCancel` 在旧语义上 `expected:<0> but was:<1>` 纯 AssertionError RED → GREEN 3/3；锁定测试 SHA 在 RED 与 GREEN/HEAD 间不变（脚本实测）。设备集成类 `V6AcceptanceInstrumentedTest` 与 `HarnessAndQueueBugfixInstrumentedTest` 共 **14** 项全过。原始 JSON：`logs/cont-debug-c1/cont-debug-c1-summary.json`（本地 gitignore 证据目录）。
2. **C2（提交 `4d5b18245fc585a9b1fce12704e7346eefabbbca`）**
   - 根因：`DocxCodec.markdownToDocx` 的 `relsXml` 分支在 `templateDocx != null` 时直接把新 `rIdLink1..n` 追加到模板原有 `word/_rels/document.xml.rels` 的 `</Relationships>` 前，不去除同 `Id` 的旧条目。文档工坊导入 DOCX 后始终以原文件为模板导出（界面标「含原 Word 模板样式」）；用自己导出的 DOCX 当模板再次编辑链接保存时，`rIdLink1` 等出现重复 `Id`（违反 OPC 唯一性约束，Word 判包损坏或取第一个旧 Target），超链接仍指向旧 URL。
   - 修复：解析模板 `.rels` 的 `Relationship` 元素，按 `Id` 去重并跳过与本次新超链接 `Id` 冲突的旧关系（非超链接与样式关系完整保留并转义属性），再追加新超链接关系；无模板分支仍原样输出 `rIdStyles` + 新超链接。
   - 本波为**纯测试 RED（RED 前生产代码 0 改动）**：`DocxTemplateRelUniqueRedJvmTest` 3 项中 2 项目标方法先失败（M1 重复 Id 断言 `expected:<2> but was:<1>` 类、M2 目标 URL 列表含旧/新两项），正对照无链接模板 1 项通过 → 修复后 3/3 过且与既有 `DocxAndMarkdownEditingTest` 同过，锁定测试 SHA 不变。设备侧文档/工坊 4 个测试类共 **18** 项全过。原始 JSON：`logs/cont-debug-c2/cont-debug-c2-summary.json`。
3. **C3（提交 `8060ad5bde97f43b44352b8954f96c4db156320e`）**
   - 根因：`MarkdownInlineParser.mathDelimiterAt` 对单 `$` 无任何前后字符限制，找闭合 `$` 时不排除紧跟数字的 `$`，导致美元价格区间（如 `$0.05 到 $0.10`、`$100 到 $200`）把中间中文「到」吞进 `MarkdownInlineMath`（在预算类 App 中模型/用户写价格极常见）。
   - 修复：仅对单 `$` 定界增加 `findSingleDollarClosing`（内容首尾非空白、闭 `$` 前一个字符非空白且闭 `$` 后不紧跟数字、不紧贴另一个 `$`），`$$`、`\(...\)`、`\[...\]` 规则不变。
   - 纯测试 RED（RED 前生产代码 0 改动）：2 个价格区间用例先失败（`ComparisonFailure` 实际含 `MarkdownInlineMath`）→ GREEN 3/3 且既有 `MarkdownParserTest`/`MarkdownExtendedTest` 全过，测试 SHA 不变；设备 `LatexAlignmentTest` **3** 项通过。
   - **诚实披露**：正式 RED 前有 1 次测试源码把 `$x`/`$a` 写成 Kotlin 字符串模板未加 `\$` 转义导致**纯编译失败（0 测试执行，未计入 RED）**，修正转义后取得上述正式 RED；已如实记录在 `logs/cont-debug-c3/` 原始验证 JSON 中。
4. **C4（提交 `8aedcda6713a272cfef0b7e2d2026290fb34c595`）**
   - 根因：`validateToolCallArguments` 的 `matchesBasicJsonType` 用 `toLongOrNull()` 判 `integer`，误拒 JSON Schema 规范中零小数部分的合法整数形式 `3.0`、`-2.0`、`1e2`（模型输出整数常带 `.0`）；`enum` 用 `v !in enumArr` 字面串相等使 `[1,2]` 误拒数值 `1.0`。
   - 修复：`integer` 改为 `BigDecimal(v.content).toBigIntegerExact()` 成功且非字符串（字符串 `"3"`、布尔 `true`、非整数 `3.5` 仍拒）；`enum` 增加 `jsonSchemaEnumEquals`（两非字符串数字原语按 `BigDecimal.compareTo == 0` 数学相等比较，其余回退原相等）。既有第七轮锁定 Schema 测试 `R7Review7ProtocolSchemaRedJvmTest`/`R7Review7SchemaPositiveJvmTest` 与 `R7WaveNProtocolRedJvmTest` 全过未改。
   - 纯测试 RED（RED 前生产代码 0 改动）：2 项目标方法纯 `AssertionError` 失败，正对照 1 项通过 → GREEN 3/3，测试 SHA 不变；设备 `R7WaveNContextAndToolsRedTest` 与 `AgentClosedLoopInstrumentedTest` 共 **11** 项全过。原始 JSON：`logs/cont-debug-c4/cont-debug-c4-summary.json`。

## 3. 审计过但经源码核实未判为 Bug 的候选项（不为凑数强报缺陷）

- 并发集合线程安全：`SteerInbox` 所有访问均在 `synchronized(lock)` 内，`unacked` 为多重集计数一致；`SendQueue` 方法均 `@Synchronized`；类级非并发可变集合扫描仅发现这 2 类已同步包装与 1 处局部播种队列。
- 取消与异常吞没：`BudgetGate` 的 `activePermits` 清理在 `NonCancellable` 中执行，`settleLocked`/`markPendingLocked`/`releaseLocked` 均有 `RESERVED` 状态前置守卫；`AgentEngine` 死循环/未配对工具补齐由统一 `emit` 移除 `unanswered` 管理。
- SSRF 与重定向：`WebFetchTool` 手动同 host/port 重定向（仅放行 `http:80 -> https:443` 升级）、拒绝 HTTPS 降级与 URL 凭据、`ensurePublicAddress` + 自定义 `Dns` 双重阻断 `0/8`、`10/8`、`127/8`、私网、链路本地、CGNAT、文档段、`>=240` 与 IPv4-mapped/ULA 地址，未发现绕过。
- XML 与 JSON 安全：`DocxCodec.esc` 已剔除 XML 1.0 非法控制字符、孤代理与 `FFFE/FFFF` 并正确转义实体，`cols` 有下限 1 保护；`JsonDepthGuard` 对 `\` 与 `"` 转义状态机处理正确；`FullMigrationEngine` v2 严格校验外部路径映射并集与数据库路径引用集合完全相等（`unmapped.isEmpty() && undeclared.isEmpty()`）。
- 小差异候选（未改代码，如实列出供后续参考）：`PersistentDraftStore.deserializeStagedDetailed` 恢复附件时仅检查 `File.isFile` 而未当场比对 JSON `sizeBytes`（后续 `toRequestMessages` 有 `file.length() == sizeBytes` 强校验兜底，不会传错文件，只影响恢复时归入 `available`/`missingNames` 的归类时机）；`RunAcceptanceManager.sameEvaluationInputs` 比较字段未含 `evidenceJson`/`actualSha256`（`verifyRun` 有事务内重读重评估保护，用户确认字段 `userConfirmedAt`/`externalOpenedAt` 已纳入比较）。

## 4. 分支测试规模变化汇总

- 冻结基线 `main`：JVM 391 项（0F/0E/2 跳过，78 套件）。
- C1 后：JVM 394 项全过（79 套件）。
- C2 后：JVM 397 项全过（80 套件）。
- C3 后：JVM 400 项全过（81 套件）。
- C4 后（当前分支代码最终全量 JVM 实测）：**JVM 403 项（0 失败、0 错误、2 跳过，82 套件）**，`lintDebug` 0 Error，隔离 `assembleDebug` / `assembleDebugAndroidTest` 全部通过。
- 后续若要在 `debug/continuous-audit` 上继续做新轮次自驱 debug，请基于分支最新提交新建测试并沿用「锁定测试 RED→GREEN SHA 不变、只推本分支、每次断言远端 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd`」规则；本说明对应的完整证据汇总另存于本机 `logs/continuous-debug-branch-summary.json`（本机证据不提交进 Git）。

---

## 5. 追加第五轮 C5 更新（本节为最新分支 tip 与 JVM 规模，覆盖前文第 1/4 节对应值）

- **C5 提交与当前分支代码 tip**：`f4c0728377ae0b1180442a72f5dd00527fb51a8d`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/f4c0728377ae0b1180442a72f5dd00527fb51a8d ），当前 `debug/continuous-audit` 分支最新代码提交即该提交（本追加说明的纯文档提交在其之上，不改 `app/` 树）。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实 Bug（C5：Markdown 单行双 `$$` 公式吞并）**：原 `isSingleLineMathBlock` 只判断行首与行尾是否为 `$$`，导致一行内两段独立公式 `$$x^2$$ 与 $$y^2$$`（或相邻 `$$a$$ $$b$$`）整行被当成一个块级公式，`MarkdownMathBlock.latex` 变成含中间文字与嵌套 `$$` 的 `x^2$$ 与 $$y^2`，KaTeX 渲染失败。修复为查找首个未转义闭合 `$$` 并要求其恰好位于行尾（同时自动修正 `startsBlock` 中同一函数对后续段落边界的判断）。
- **正式 TDD（纯测试 RED，RED 前生产代码 0 改动）**：新 JVM 测试 `MarkdownMultiDollarBlockRedTest` 3 项中目标 2 项（含中文间隔与相邻两段）在旧代码上因返回单个 `MarkdownMathBlock` 而纯 AssertionError 失败，单公式块正对照 `$$x^2 + y^2$$` 正常通过（`productionCodeModifiedBeforeRed=false`，`assertionOnly=true`）；锁定测试文件 SHA-256 为 `d3faeccbd4189bfcf0c2e22049327fca87f0662e10d88da1dfd90d7a7f95f160`，RED 与修复后分支 HEAD 实测一致。修复后 3 项转绿，且既有 `MarkdownParserTest`、`MarkdownExtendedTest`、`MarkdownAstCacheTest` 与 C3 测试同轮全过。设备隔离包 `LatexAlignmentTest` 3/3 通过。
- **披露（脚本包名笔误，0 测试执行）**：GREEN 首次设备回归脚本误把 `LatexAlignmentTest` 包名写为 `com.example.dalyoko.harness.LatexAlignmentTest`（实际包名 `com.example.dalyoko.ui.markdown.LatexAlignmentTest`），出现 `ClassNotFound`、0 测试执行（非产品失败）；全量 JVM 与 lint/隔离包构建当时已全过且源码未变，按正确包名重跑该类 3/3 通过，错误包名原始日志完整保留在 `logs/cont-debug-c5/device-LatexAlignmentTest.log`。
- **当前分支代码全量 JVM 实测**：**406 项（0 失败、0 错误、2 跳过，83 套件）**，`lintDebug` 0 Error，隔离 `assembleDebug` / `assembleDebugAndroidTest` 全部通过（前文 C4 后的 403 项为 C5 新增 3 项之前的规模）。Room v11 / `app/build.gradle.kts` / `app/schemas` 对冻结 `main` 零 diff，零新增依赖。

---

## 6. 追加第六轮 C6 更新（本节为最新分支 tip 与测试结果，覆盖前文对应分支指针）

- **C6 修复提交（当前分支最新代码提交）**：`229f488a9c66616d64283ac7fb1c0f57322a1e7e`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/229f488a9c66616d64283ac7fb1c0f57322a1e7e ）。分支汇总文档在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实高严重度缺陷（C6：Keystore 密钥永久失效后按提示重输 API Key 永远失败）**：
  - 应用自身的 `ApiKeyStore.lastLoadFailureMessage` 明确提示「Keystore 密钥已永久失效（如设备锁屏凭据变更），原密文已保留未删除；**请重新输入 API Key**」。但当密钥在 AndroidKeyStore 中处于永久失效状态时，`getOrCreateKey` 调用 `keyStore.getKey(alias, null)` 仍返回同一个失效 `SecretKey` 句柄（Android 不会自动清除已失效的密钥条目），`save` 中 `Cipher.init(ENCRYPT_MODE, key)` 再次抛 `KeyPermanentlyInvalidatedException` 并原样抛出，没有任何删除失效别名与重建密钥逻辑。结果是用户按提示重新输入 API Key 会**每次都保存失败**，只能清除应用数据（丢失全部聊天记录与配置）才能恢复。
  - 修复：`save` 保持全部逻辑在 `STORE_LOCK` 内串行化，循环最多 2 次；捕获经 `cause` 链核实的 `KeyPermanentlyInvalidatedException`/`UnrecoverableKeyException` 时，在首次失败后调用 `KeyStore.deleteEntry(alias)` 删除失效条目，第二次迭代用 `generateFreshKey` 生成全新 AES-256/GCM 密钥并重新加密，在同一 `.commit()` 中原子写入密文、IV 与 `version+1`，成功后清理 `lastLoadFailures`。非永久失效的普通 `InvalidKeyException` 不进入自愈分支、原样抛出且不触碰旧密文与版本号。
- **正式 TDD（真实 AndroidKeyStore + 默认 null 故障注入钩子，锁定测试与 RED 字节一致）**：
  - 测试使用随机 `profileId` 与 `finally` 清理，绝不触碰默认 `deepseek` 密钥槽位；首次 `store.save` 用真实 Keystore 密钥完成加密落盘，随后注入钩子模拟下一次 `Cipher.init` 抛真实 `KeyPermanentlyInvalidatedException`。
  - RED（仅加默认 `null` 的 `encryptCipherInitHookForTest` 字段与空调用点，业务零改动）：目标方法 `c6_resaveAfterKeyPermanentlyInvalidatedMustRebuildAliasAndSucceed` 失败为纯 AssertionError（断言栈头实测：`java.lang.AssertionError: ...实际异常=KeyPermanentlyInvalidatedException`），2 个正对照（非永久失效 `InvalidKeyException` 仍失败且不覆盖旧密文/不增版本、正常存取/清除版本递增语义）通过。锁定测试文件 SHA-256 = `1141a309702949be6b81170c83f430e718cc1c317374ad68d4e60facbf387838`，方法块 SHA-256 在 RED/GREEN 间不变（记录于 `logs/cont-debug-c6/verified-red-summary.json`）。
  - GREEN：锁定测试类 **3/3 × 3 个独立进程（每次前 `pm clear` 隔离包）全部通过**（自愈后真实 Keystore 重新加解密读回新 Key、版本恰增 1），测试文件 SHA-256 与 RED 字节一致。既有 `AgW1ApiKeyStoreRedTest`（2/2，含并发保存版本与解密失败不删密文契约）与 `SendSnapshotInstrumentedTest`（4/4）设备回归通过；全量 JVM **406 项（0 失败、0 错误、2 跳过，83 套件）** 与 `lintDebug` 0 Error 通过。
  - **诚实披露**：首次 GREEN 隔离构建因补丁脚本在 `generateFreshKey` 头部拼接时前缀区间未对齐，产生重复 `val alias`/`val generator` 声明导致**纯编译失败（0 测试执行）**，在跑任何 GREEN 测试前已去重修正，上述结果均来自随后干净通过的真实编译与测试运行。

---

## 7. 追加第七轮 C7 更新（本节为最新分支代码提交与测试结果）

- **C7 修复提交（分支代码 tip）**：`e33cdc1f9fe73ce01c8c456384205e659645862d`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/e33cdc1f9fe73ce01c8c456384205e659645862d ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实 Bug（C7：工具结果尾部未完结分支在分支对比与全分支导出中整支消失）**：
  - 根因：`TaskCoordinator` 中工具消息以 `role = TOOL` 真实节点串在 `parentId` 链上（`appendMessage` 会把 `currentLeafId` 更新到这些节点），而正常代码路径会让分支末端停在 `TOOL` 行：`MAX_STEPS` 达到步数上限（`AgentEngine` 在发完最后一批工具结果后直接返回）、死循环熔断 `TOOL_ERROR`、工具结果落库后下一轮模型请求网络/预算异常或用户停止；此外每次工具后续模型回复尚在 `STREAMING`（`partial` 行状态为 `STREAMING`）时该分支也处于工具尾部。
  - `listLeafSummaries` 原先把所有非流式消息（含 `TOOL`）的父 id 放入 `parentIdsWithActiveChild`（排除其父 `A1`/`T_{k-1}`），但候选叶又加 `it.role != MessageRoles.TOOL` 把 `TOOL` 自身排除——父被儿子排除、儿子被角色过滤排除，结果整条分支从叶列表中消失。连带 `BranchCompareSheet` 漏列分支（全处于此状态时误显「当前还没有可对比的分支消息」）且当前分支 `isCurrent` 不成立、`ConversationExporter.exportAllBranches` 漏导出该分支（全部分支处于此状态时输出「暂无分支消息记录」）、`exportBranch` 头部 `分支数` 少算。另外 `currentLeafId` 指向 `STREAMING` 草稿行时原 `isCurrent = leaf.id == currentLeafId` 也永远不匹配其所属非流式叶分支。
  - 修复：`listLeafSummaries` 按**全部非流式节点**计算图叶子（去掉 `role != TOOL` 过滤），`leafId` 保留真实非流式末端 id 使 `reconstructBranchPath` / `compareBranches` / `exportAllBranches` 还原完整根到叶路径（含工具调用与工具结果），`isCurrent` 在 `currentLeafId` 为流式草稿时映射到其唯一无分叉非流式叶祖先。`BranchCompareSheet`「切换到左/右分支」改用新增 `ChatViewModel.selectBranchLeaf`（允许切到非流式真实分支末端；`Timeline` 与 `TurnPlan` 原生支持工具尾部叶，`planTurn` 亦有专门投影修复），原 `vm.select` 的「完整问答才可手动选为位置」契约与 `BranchExplorer` 完全不变。
- **正式 TDD（纯测试 RED，RED 前生产代码 0 改动）与测试锁定**：
  - 新 JVM 测试 `BranchToolLeafVisibilityRedTest` 共 4 项：3 个目标用例（工具尾 `MAX_STEPS`/停止叶、工具后续 `STREAMING` 续轮期间分支保留与当前标记、普通分支与工具尾分支并存时的 `exportAllBranches`/`exportBranch` 分支数/`compareBranches`）在旧代码上全部失败为纯断言异常（`assertionOnly=true`，0 error，正对照完整问答分支 1 项通过）。
  - 最终生效的纯测试 RED 锁定测试文件 SHA-256 = `fcb4ee68b782f01142e675bec1ea5194221d94f4ccaa8e9a534d233ec4692930`，4 个测试方法块 SHA-256 在 RED v2 与 GREEN/提交后 HEAD 间逐字节一致（记录于 `logs/cont-debug-c7/verified-red-summary.json` 与 `cont-debug-c7-summary.json`）。
- **诚实披露（测试夹具参数修正 v1→v2 全流程留痕，断言与期望值零改动）**：
  - 首版测试 v1（SHA-256 `9ef748e7f171e76c9ba46e0fbf9cdf66cb740c6c96956f45be4a15dba0ef5fdd`，摘要备份于 `logs/cont-debug-c7/verified-red-summary-v1.json`）的纯测试 RED 同样 3 红 1 正对照通过；首次 GREEN 尝试中 `listLeafSummaries` 核心断言与 3 个既有 JVM 回归类（`BranchCompareTest` 5/5、`ConversationExporterTest` 6/6、`BranchAndSegmentReviewJvmTest` 4/4）已全部通过，仅剩 M2 第 83 行与 M3 第 110 行两处断言失败。
  - 根因是**测试夹具自身传参错误**：这两处在方法后半段调用 `ConversationExporter.exportAllBranches(conversation = null, ...)` 并断言输出含「当前活跃分支」标签；而导出器只从 `conversation?.currentLeafId` 取当前叶（`conversation = null` 时恒为 `null`，不存在可标记的当前分支），并非产品缺陷。
  - 处理：**未改、未删、未放宽任何 `assert` 行或期望值**，只把这两处 `exportAllBranches` 的第一个参数从 `null` 改为携带对应真实 `currentLeafId` 的 `ConversationEntity` 夹具（M2 用流式草稿 `mB_s1`，顺带覆盖流式草稿映射；M3 用工具尾 `fork_tool_c7`）。脚本已重构 v1 字节并验证 SHA-256 与 v1 记录完全相等，且逐行比对确认 v1/v2 全部 `assert` 行集合完全一致（M1 与 M4 方法块 SHA-256 与 v1 相等）。随后用 `git apply -R` 临时撤下全部 4 个生产文件修复、`git diff --quiet` 确认生产树回到基线，重跑**修正后的纯测试 RED v2**（仍 3 红 1 正对照，测试 SHA 变为 `fcb4ee68b782f01142e675bec1ea5194221d94f4ccaa8e9a534d233ec4692930`），再 `git apply` 恢复生产修复并逐文件验证 SHA 与修复态完全一致后才跑 GREEN v2。两轮 RED 与首次 GREEN 日志、v1 测试源码与 v1 摘要均保留在 `logs/cont-debug-c7/`。
- **GREEN 与回归实测**：目标新类 4/4 及上述 3 个既有 JVM 回归类全过（锁定测试 SHA 与方法块 SHA 与 RED v2 一致）；分支全量 JVM **410 项（0 失败、0 错误、2 跳过，84 套件）**、`lintDebug` 0 Error、隔离 `assembleDebug`/`assembleDebugAndroidTest` 全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`DemoExperienceInstrumentedTest` 2/2、`PermissionAndCompactInstrumentedTest` 4/4、`StrictAttachmentBudgetUiAndExampleInstrumentedTest` 2/2，共 **8/8** 项全过。Room v11 / `app/build.gradle.kts` / `app/schemas` 对冻结 `main` 零 diff，零新增依赖。

<!-- CONT-DEBUG-DOCS:C7 -->

---

## 8. 追加第八轮 C8 更新（本节为最新分支代码提交与测试结果）

- **C8 修复提交（分支代码 tip）**：`2d790a5f64c537485df0ca2a9d93334fa692cb5a`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/2d790a5f64c537485df0ca2a9d93334fa692cb5a ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实权限/设置一致性缺陷（C8：检查点「零工具」选择 `[]` 在上下文编辑器中被显示并回存为全工具组，静默重新开启联网等工具）**：
  - 根因：检查点元数据 `selectedToolGroupsJson = "[]"` 在**执行期**明确表示零工具——`TaskCoordinator.checkpointToolNames` 对 `parseToolScope` 返回的 `ToolScope.Unrestricted`（即空数组 `[]`）显式映射为 `emptySet()`，源码注释写明「Unlike scheduled task payloads, an empty checkpoint selection means no tools」；`V86LongContextAndContextInstrumentedTest` 亦明确断言无先前 meta 的分支「must NOT write `[]` that zeroes tools」并因此使用 `[\"*\"]` 哨兵表示不受限。注意定时任务 `task.toolGroupsJson` 的 `[]` 是另一种有意契约（表示不受限），本轮未改动 `ScheduledTaskPayloadCodec.parseToolScope` 本身。
  - 但 `ChatViewModel.loadContextEditorDefaults` 用 `(parseToolScope(...) as? ToolScope.Restricted)?.groupKeys` 读取，空数组 `[]` 返回的 `ToolScope.Unrestricted` 强转为 `null`，于是回退到 `ContextToolGroups.ALL`（3 个工具组全选，含 `network` 联网检索）。真实触发链：用户在上下文编辑器取消全部工具组并生成 → 写入 `"[]"`、执行确实零工具 → 下次再打开编辑器看到全部 3 组被勾选 → 不改动直接再生成可编辑上下文 → 把全部工具组重新写回检查点，把用户明确关闭的工具（含联网）静默重新开启。
  - 修复：仅改 `loadContextEditorDefaults` 的 `priorGroups` 计算为三态分支：`Restricted -> ts.groupKeys`；`Unrestricted`（检查点 `[]`）-> `emptySet()`；`Invalid`（含 `"*"` 哨兵与损坏 JSON）-> `null` 保持原回退逻辑（`"*"` 哨兵仍回退全部工具组，`["planning"]` 等非空受限选择仍精确加载原组集合）。
- **正式 TDD（纯测试仪器 RED，RED 前生产代码 0 改动、无需任何新钩子）**：
  - 新仪器测试 `C8EmptyToolSelectionRedTest`（只对隔离包 `com.example.dalyoko.validation`、离线演示模式本地摘要 0 模型付费调用）共 3 项：M1 覆盖「`[]` 检查点加载编辑器应为 0 勾选，且不改动直接 `runEditableCompact` 回存的新检查点 JSON 数组长度仍为 0」；M2 正对照 `"*"` 哨兵仍加载全部 3 组；M3 正对照 `["network"]` 仍精确加载 `network` 一组。
  - 正式 RED：M1 纯 `java.lang.AssertionError` 失败（实测栈头：`checkpoint selectedToolGroupsJson=[] means zero tools at execution; editor must load 0 checked groups, got [workspace_files, planning, network]`），M2/M3 通过，共运行 3 项、失败 1 项、通过 2 项、0 崩溃/超时，`productionCodeModifiedBeforeRed=true` 字段为 `false`（脚本断言 `git diff --quiet`）。
  - 锁定测试文件 SHA-256 = `80af3c6a4618c5b4602a618a697b77696525c3869894f023c7a3f2495ee3a141`，3 个方法块 SHA-256 在 RED 与 GREEN 提交间逐字节不变（记录于 `cont-debug-c8-summary.json`）。
- **诚实披露（正式有效 RED 之前的 2 次零测试执行准备失误）**：
  - RED 首次启动时脚本在写完测试文件后、进入任何 Gradle 构建或仪器测试执行之前，因误写 subprocess.check_output(...).returncode（bytes 无该属性）抛 AttributeError 中止，0 构建、0 测试执行；修正为 subprocess.run(..., check=True) 后重新执行正式纯测试 RED，本行即最终采用的有效 RED。
  - 第二次 RED 尝试在隔离测试 APK 编译阶段失败（compileDebugAndroidTestKotlin：测试源码 viewModelScope.cancel() 漏写 import kotlinx.coroutines.cancel 导致 Unresolved reference 'cancel'），0 测试执行（非产品失败、不计 RED），生产代码仍未改动。补齐该 import 后重新执行正式纯测试 RED；首次编译失败日志保留于 logs/cont-debug-c8/red-inst-build-compile-fail-1.log。
- **GREEN 与回归实测**：锁定新类 **3/3 × 3 个独立进程**（每次前 `pm clear` 断言 `Success`）全部通过，测试文件 SHA-256 与 RED 字节一致。既有设备回归：`com.example.dalyoko.harness.V86LongContextAndContextInstrumentedTest#d02_normalAndEditableCompactInheritToolScopeAttachmentsSummarySourcesAndUnrestrictedSafe` 1/1、`com.example.dalyoko.harness.PermissionAndCompactInstrumentedTest` 4/4、`com.example.dalyoko.ui.chat.V86SourcePeekAndSummaryListUiInstrumentedTest` 2/2，全部通过。分支全量 JVM **410 项（0 失败、0 错误、2 跳过，84 套件）**、`lintDebug` 0 Error、隔离 `assembleDebug`/`assembleDebugAndroidTest` 全部通过。Room v11 / `app/build.gradle.kts` / `app/schemas` 对冻结 `main` 零 diff，零新增依赖。

<!-- CONT-DEBUG-DOCS:C8 -->

---

## 9. 追加第九轮 C9 更新（本节为最新分支代码提交与测试结果）

- **C9 修复提交（分支代码 tip）**：`a94117e49e69a059280d879f87664955d4ef6b6a`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/a94117e49e69a059280d879f87664955d4ef6b6a ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实状态配对缺陷（C9：跨轮复用工具 id 或被拒 `todo_write` 误配早期成功结果，聊天页任务清单显示从未生效的计划）**：
  - 根因：`TodoPlanCodec.latestFromPath`（被 `ChatScreen` 的 `val todos = remember(messages) { TodoPlanCodec.latestFromPath(messages) }` 直接用于界面任务清单卡片）先把全分支所有非 `"ERROR:"` 开头的 `TOOL` 消息 `toolCallId` 汇总成一个全局集合 `toolResultIds`，再对每个助手消息里的 `todo_write` 用 `it.id in toolResultIds` 判定「该调用已成功执行」。这没有核对结果行是否属于这次助手调用：
    - 模型/兼容代理跨轮复用工具 id（很常见：每次响应首个工具调用固定叫 `"call_0"` 或 `"call_1"`）时，后一轮 `todo_write` 被用户拒绝（`"ERROR: Tool call denied by user."`）或参数校验失败未执行（`"ERROR: Invalid tool arguments..."`），却因 id 出现在早一轮成功结果里而被判成功，把**被拒绝/从未生效的计划**显示到用户任务清单上；
    - 同样地，先前几轮无关工具（如 `files_read`）成功的 `toolCallId` 与后来失败的 `todo_write` 撞 id 时，也会把从未执行成功的 `todo_write` 当作已生效计划返回（本该返回空或上一次真正成功的 `todo_write`）。
  - 修复：`latestFromPath` 倒序遍历助手消息，只在该助手消息后**紧邻的连续 `TOOL` 消息段**（与 `Timeline.kt` 配对助手与工具结果的规则一致）内按 `toolCallId == call.id` 查找自身结果，且内容不以 `"ERROR:"` 开头才算成功；当前助手消息没有成功的 `todo_write` 结果就继续向前找上一次真正成功执行的 `todo_write`（`AgentPlanFeaturesTest` 的未落库调用忽略、既有顺序契约完全保留）。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 0 改动）**：
  - 新 JVM 测试 `TodoPlanResultPairingRedTest` 共 4 项：M1（跨轮复用 `"call_0"`，后一轮 `todo_write` 被拒绝仍应显示上一轮成功计划）与 M2（`files_read` 成功结果 `"call_1"` 不得把后一轮失败的 `todo_write` `"call_1"` 变成有效计划，应返回空列表）在旧代码上全部失败为纯断言异常；M3（最近成功计划胜出、忽略失败/未落库尾部）与 M4（同一并行批次兄弟工具失败但 `todo_write` 自身成功仍采用其计划）为正对照，在旧代码上即通过。
  - 锁定测试文件 SHA-256 = `29bcbcd377798c1d1e43e9fd0e7138c16f4a746622f523a63845aec1124ed748`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。本轮正式 RED/GREEN 全流程**零披露事故**（`disclosures = []`）。
- **GREEN 与回归实测**：新测试 4/4 与既有 `AgentPlanFeaturesTest` 全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **414 项（0 失败、0 错误、2 跳过，85 套件）**、`lintDebug` 0 Error、隔离 `assembleDebug`/`assembleDebugAndroidTest` 全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`PermissionAndCompactInstrumentedTest` 4/4、`CheckpointScopeTest` 4/4、`AgentClosedLoopInstrumentedTest` 5/5，共 **13/13** 项全过（含 `PermissionAndCompactInstrumentedTest` 中真实 `TaskCoordinator` 跑离线演示 `todo_write` 链的 `demoTodoChainCompletesAndPersistsFinalPlanState`）。Room v11 / `app/build.gradle.kts` / `app/schemas` 对冻结 `main` 零 diff，零新增依赖。

<!-- CONT-DEBUG-DOCS:C9 -->

---

## 10. 追加第十轮 C10 更新（本节为最新分支代码提交与测试结果）

- **C10 修复提交（分支代码 tip）**：`4067381916627e9cb87fb45bd0c2a7df316467bd`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/4067381916627e9cb87fb45bd0c2a7df316467bd ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实高严重度预算熔断缺陷（C10：工具内部触发预算上限异常被吞为普通工具错误，预算弹窗弹出后后台仍继续执行副作用工具与模型请求）**：
  - 根因：`AgentEngine.run` 对**模型请求**异常有明确特判 `if (error is BudgetExceededException) throw error`（第 144 行）让预算耗尽立即终止循环，`TaskCoordinator` 外层专门 `catch (e: BudgetExceededException)` 把 run 标记失败、写入格式化预算错误与「预算限制已暂停发送」步骤并暂停自动队列。但同函数内**工具执行** `tool.execute` 的 `catch (error: Exception)` 漏了这一特判——当工具内部发起受 `BudgetGate` 管理的调用（如 `task` 子代理的 `baseProvider` 走任务预算门，触发 `MAX_REQUESTS` 请求次数上限、`TASK_LIMIT`/`DAILY_LIMIT` 预算超限或严格模式 `NO_UPPER_BOUND_STRICT` 拦截）抛出 `BudgetExceededException` 时，被工具 catch 吞掉并转成普通字符串 `"ERROR: Tool execution failed: ..."`。
  - 后果：`BudgetGate` 在拦截时已通过 `_budgetBlocks` 发射预算拦截事件（UI 弹出预算处理框），但 `AgentEngine` 在弹窗背后**继续执行同一批次后续有副作用的工具调用、继续发起后续模型请求**，把预算熔断当成一次普通工具失败让模型自行重试/绕道，违背预算硬上限语义；同时模型层的预算弹窗与后台继续执行相互矛盾。
  - 修复：①工具 `catch (error: Exception)` 首行增加与模型请求一致的 `if (error is BudgetExceededException) throw error`，不再进入死循环计数/普通工具错误转换；②`AgentEngine.run` 外层新增 `catch (be: BudgetExceededException)`，在 `NonCancellable` 上下文中为剩余尚未作答的 `unanswered` 工具调用补发 `CANCELLED_TOOL_RESULT`（`toolIsError = true`）配对消息并尽力通过 `onMessage` 落库，然后原样重抛 `be`。这样既保证预算硬熔断立即生效（交由 `TaskCoordinator` 既有预算收尾路径处理），又保证数据库 `tool_calls` 与 `role=tool` 严格配对、后续分支上下文保持合法可用。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 0 改动）**：
  - 新 JVM 测试 `AgentToolBudgetAbortRedTest` 共 4 项：M1（批次第 1 个工具抛预算超限即传播、同批第 2 个副作用工具不执行、模型只调用 1 次、未答 `tool_call` 全部补齐配对）与 M2（前置工具成功、第 2 个工具预算超限后补齐剩余 `CANCELLED_TOOL_RESULT` 配对行且顺序精确为 `b0,b1,b2`）在旧代码上失败为纯 `AssertionError`（实测旧代码 `outcome=Success` 继续执行副作用工具并发起第 2 次模型请求返回「不应发生的后续模型回答」）。M3（模型请求自身抛预算超限直接传播）、M4（普通 `IllegalStateException` 工具异常仍转为工具错误并继续下一轮拿到最终回答 `COMPLETED`）为正对照，RED 即通过。
  - 锁定测试文件 SHA-256 = `4004fb297b698ca6b5d21fa3e9a2d24f07fa02ea37738822636302168c1da3f9`，4 个测试方法块 SHA-256 在 RED、失败 GREEN 尝试 1 与最终 GREEN/HEAD 间逐字节一致。
- **诚实披露（失败尝试全程留痕，锁定测试 SHA 始终未变）**：
  - 首次 GREEN 尝试（Gradle 日志完整保留于 logs/cont-debug-c10/green-targeted-jvm-gradle-attempt1-failed.log）：补丁脚本误用与第 144 行模型 catch 完全相同的字符串 if (error is ...BudgetExceededException) throw error 作为工具 catch 已打补丁的幂等标记，导致误判跳过第一处工具 catch 替换、只插入外层 BudgetExceededException catch；目标测试如实失败 2 项（工具 BudgetExceededException 仍被吞为工具错误并继续后续工具与第 2 次模型调用，outcome=Success 而非抛出），既有 5 个 Agent 测试类（共 29 项）全部通过。测试文件与 4 个方法块 SHA-256 全程未变（仍为正式 RED 锁定的值）。随后改用 OLD_TOOL_CATCH 完整代码块精确替换补上工具 catch 一行并重跑完整 GREEN 全部通过。
- **最终 GREEN 与回归实测**：新测试 4/4 与既有 `AgentEngineTest`、`AgentLoopV3Test`、`AgW3AgentLoopAndDiffRedJvmTest`、`AgW3RuntimeHooksSeamJvmTest`、`SubagentTaskToolTest` 全部通过；分支全量 JVM **418 项（0 失败、0 错误、2 跳过，86 套件）**、`lintDebug` 0 Error、隔离 `assembleDebug`/`assembleDebugAndroidTest` 全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`AgentClosedLoopInstrumentedTest` 5/5、`StrictAttachmentBudgetInstrumentedTest` 5/5、`PermissionAndCompactInstrumentedTest` 4/4，共 **14/14** 项全过。Room v11 / `app/build.gradle.kts` / `app/schemas` 对冻结 `main` 零 diff，零新增依赖。

<!-- CONT-DEBUG-DOCS:C10 -->

---

## 11. 追加第十一轮 C11 更新（本节为最新分支代码提交与测试结果）

- **C11 修复提交（分支代码 tip）**：`0d4a195dcc24f87b11d02eb55d48446c9342dbcb`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/0d4a195dcc24f87b11d02eb55d48446c9342dbcb ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实 PDF 导出排版缺陷（C11：跨页表格无表头/表头孤立页底、超高表格行溢出页底裁剪丢失、引用背景与文字向右越出边距 16px）**：
  - 根因（`PdfExporter.kt`，文档工坊导出 PDF 与试做 PDF 结果卡 `TrialResultCardGenerator` 共用此引擎）：
    1. `TableRowFlow` 声明了 `keepWithNext = isHeader`，但 `paginate` 的 `TableRowFlow` 分支完全不检查 `keepWithNext`，也没有跨页重复表头逻辑——表头孤立在上一页底部，后续页数据行全部无表头。
    2. 超高表格行（窄列长文本使 `rowH` 超过整页正文高度 `842-56-56=730px`）只在 `current.isNotEmpty()` 时翻页一次，单页放不下也不按行内容分片，`Placed` 整块绘制到 `PAGE_H(842)` 页底之外：底部大量文字在 PDF 页边界被永久裁剪丢失，且表格文字与边框穿进底部边距（`y > 786`）和页脚区。
    3. `MarkdownQuote` 传了 `leftPad = 14f` 但 `makeTextLayout` 固定用全宽 `CONTENT_W(499)` 排版，绘制平移到 `M_LEFT+14` 后背景矩形右缘到 `drawW + 2`，实测引用背景最大 X 达 **562px**，超出右边距边界 `547px`（`595-48`）达 15px（文字排版宽度也相应超出右边距）。
  - 修复：①`makeTextLayout` 增加默认参数 `width: Int = CONTENT_W`，引用块传 `CONTENT_W - 14`；背景矩形右缘由 `drawW + 2f` 改为 `drawW`（右缘恰为 `M_LEFT + leftPad + (CONTENT_W - 14) = 547`）。②`Placed` 增加默认字段 `sliceOffsetY: Float = 0f`，`paginate` 内新增局部 `paginateTableRows` 连续处理一个表格的 `TableRowFlow` 组：表头与下一行最小高度一起预留避免孤立表头（落实 `keepWithNext`）；跨页或行内超页时按水平条带分片（每个分片严格限制在 `y <= PAGE_H - M_BOTTOM = 786` 内，`drawPage` 按 `sliceOffsetY` 平移并裁剪在单元格框内），每页放置数据分片前自动补画该表表头。
- **正式 TDD（纯测试仪器 RED，RED 前生产代码 0 改动、无需新钩子）**：
  - 新仪器测试 `PdfTablePaginationAndMarginRedTest` 用 Android `PdfRenderer` 把 `exportMarkdownToPdf` 输出 PDF 渲染为位图，直接读像素统计验证：M1 多页表格表头填充色 `#F2F4F7` 在含表格页上重复出现；M2 超高表格行（8 窄列首列 600 字）所有页在底边距带 `y∈[789.5,803.5]` 非白像素数为 0 且多页流动；M3 引用背景色 `#F6F7F9` 最大 X ≤ `548.5`（右边距 547 + 1.5 容差）且背景确实存在；M4 单页短表正对照。
  - 正式 RED：M1/M2/M3 三方法纯 `java.lang.AssertionError` 失败（实测栈头：底边距带非白像素 `expected:<0> but was:<473>`；引用 `maxX=562.0`；表头 `pages with header=1, total pages=3`），M4 通过；共运行 4 项、失败 3 项、通过 1 项、0 崩溃/超时，生产代码 0 改动。
  - 锁定测试文件 SHA-256 = `083284936ffa29b8a335acda668bf51559946774700282b95c94a3221cc5ca97`，4 个方法块 SHA-256 在 RED 与 GREEN 间逐字节不变。
- **GREEN 与回归实测**：锁定新类 **4/4 × 3 个独立进程**（每次前 `pm clear` 断言 `Success`）全部通过，测试文件 SHA 不变。既有设备回归：`com.example.dalyoko.data.document.DocumentEngineInstrumentedTest` 3/3、`com.example.dalyoko.harness.AgW4SeamGreenTest` 3/3、`com.example.dalyoko.harness.AgW4DeviceRedTest` 5/5、`com.example.dalyoko.harness.trial.TrialV71SafetyInstrumentedTest` 14/14，共 **25/25** 项全部通过。分支全量 JVM **418 项（0 失败、0 错误、2 跳过，86 套件）**、`lintDebug` 0 Error、隔离构建全部通过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮正式 RED 与 GREEN 零失败尝试（`disclosures = []`）；GREEN 前用脚本预检全部补丁锚点次数（初稿发现 2 处锚点文本/循环变量名问题，未执行任何构建即修正并验证 8 锚点各恰好匹配 1 次）。

<!-- CONT-DEBUG-DOCS:C11 -->

---

## 12. 追加第十二轮 C12 更新（本节为最新分支代码提交与测试结果）

- **C12 修复提交（分支代码 tip）**：`ac0b9b223be8450ea3f0e7590f0e0bec97800022`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/ac0b9b223be8450ea3f0e7590f0e0bec97800022 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实格式校验误判（C12：试做分支 Markdown 验证与结果卡把合法闭合的代码块误判为围栏未闭合）**：
  - 根因：`TrialFormatChecks.verifyNonPdf` 的 `MD` 分支用 `text.lines().count { it.trimStart().startsWith("```") }` 行数奇偶判定围栏是否闭合。它被 `TrialManager` 分支修改文件验证（直接决定 `LEVEL_PASS` / `LEVEL_FAIL`）与 `TrialResultCardGenerator` 结果卡 `.md` 有效性检查共同调用。该计数规则违背 CommonMark 与 App 自身 `parseFenceOpening`/`isFenceClosing`：①闭合围栏后带非空文字的行（如代码块内演示的 ` ```not-a-closing-fence `）根本不是闭合围栏，却被多算 1 个；②四反引号开启的外块里的三反引号行不满足长度 ≥ 4，不会闭合外块，却被重复计数；③信息串含反引号的 ` ``` `code` ` 行按规则不是围栏起始（`parseMarkdown` 解析为普通段落、0 个代码块），却被当成未闭合围栏；④完全不识别 `~~~` 波浪号围栏（未闭合波浪号围栏被当成闭合放过）。
  - 修复：新增 `hasUnclosedMarkdownFence(text)` 状态机，规则与 `MarkdownParser` 对齐（≤3 前导空格、`` ` `` 或 `~` 连续 ≥3 个、反引号围栏信息串不含反引号、闭合要求同字符、长度 ≥ 开启长度且后缀全为空白），只在 EOF 时仍有开启围栏才判未闭合。真正未闭合反引号围栏仍拒绝（保留既有锁定测试 `TrialSegmentCodecTest` 断言），不误伤合法嵌套示例与后缀演示文本。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 0 改动）**：
  - 正式生效的 RED（v2）：新 JVM 测试 `TrialFormatFenceStateRedTest` 4 项中 M1（非闭合后缀行不误判闭合，且真正未闭合带后缀围栏仍判未闭合）、M2（四反引号块内三反引号行不误闭合，同时断言与 `parseMarkdown` 的 `MarkdownCodeBlock` 数量一致）、M3（含反引号信息串行按 `parseMarkdown` 为段落不算开启围栏，且未闭合波浪号围栏仍判未闭合）全部纯 `AssertionError` 失败（`assertionOnly = true`，0 error），M4 正对照（反引号真未闭合仍拒、反引号闭合过、波浪号闭合过，旧代码与修复后均成立）通过。`productionCodeModifiedBeforeRed = false`（`git diff --quiet` 断言）。
  - 锁定测试文件 SHA-256 = `954f4c4b8f35f87aba84b1c47157b096f1af824c47e6c7ae490d03b1d6f3f7a2`，4 个测试方法块 SHA-256 在 RED v2 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `TrialSegmentCodecTest`、`CsvFormulaSafetyTest` 全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **422 项（0 失败、0 错误、2 跳过，87 套件）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`TrialV71SafetyInstrumentedTest` 14/14、`V7AcceptanceInstrumentedTest` 4/4、`TrialV72DataIntegrityInstrumentedTest` 8/8，共 **26/26** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露（首轮 RED v1 未通过干净门禁，不冒充正式 RED，已完整留痕）**：
  - 首轮 RED（v1）未通过脚本干净门禁（不冒充正式 RED）：v1 在旧生产代码上运行 4 项、纯 AssertionError 失败 4 项、0 error、生产代码 0 改动；M1/M2/M3 三个目标按预期失败（M1 在测试行 17、M2 在行 25、M3 在行 35），但正对照 M4 也在测试行 41 失败——原因是测试作者把两条『新状态机才满足』的负向断言（未闭合 ~ 波浪号围栏须判未闭合、以及含非闭合后缀行导致旧奇偶计数凑成偶数的块）误放进了正对照，而旧代码对 ~ 围栏不计数、奇偶计数凑偶判通过。处理：未删除任何产品验证断言，仅把这 2 条负向断言分别移入本来就失败的 RED 目标方法 M3、M1（固定测试方法名不变），M4 只保留在旧代码与修复后都成立的 3 条断言（反引号未闭合拒绝、反引号闭合通过、波浪号闭合通过）。v1 测试文件备份、v1 verified-red 摘要与首轮失败日志均保存在 logs/cont-debug-c12/（test-v1-not-clean.kt、verified-red-v1-not-clean.json、red-v1-jvm-gradle-4-failed.log）。随后在 RED 前生产代码仍 0 改动的干净状态下重跑正式纯测试 RED v2：4 项中 M1/M2/M3 共 3 项纯 AssertionError 失败、M4 正对照通过、0 error，正式锁定该 v2 测试文件 SHA 与方法块 SHA 后完成 GREEN。

<!-- CONT-DEBUG-DOCS:C12 -->

---

## 13. 追加第十三轮 C13 更新（本节为最新分支代码提交与测试结果）

- **C13 修复提交（分支代码 tip）**：`32c5d8bd08e762effd34d96b792ef46b910c1283`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/32c5d8bd08e762effd34d96b792ef46b910c1283 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实提醒日期谎报缺陷（C13：跨应用系统闹钟 tool 按 dayOffset 宣称日期，而系统闹钟实际只定下一次该时刻导致提前或延后响铃）**：
  - 根因：`DeviceBridge.setReminder` 在 `method = "alarm"`（工具默认方式）时，把含 `dayOffset` 偏移的 `targetMillis` 格式化进 `label` 返回给用户/模型作为已设置闹钟日期；但传给 Android `AlarmClock.ACTION_SET_ALARM` 的 Intent 只有 `EXTRA_HOUR`/`EXTRA_MINUTES`（且 `EXTRA_SKIP_UI = true` 直接写入系统时钟，无确认页让用户发现日期不对）。Android 系统闹钟 Intent 协议**没有日期参数**，只会按「下一次该时刻」触发。例如实测 01月01日 下午设「明天 18:00 闹钟」（`dayOffset=1`），系统闹钟实际在 **01月01日 18:00（当天几小时后）** 就响，工具却回复「已调用系统时钟设置闹钟：01月02日 18:00」；设 `dayOffset=2`（2 天后）或 `dayOffset=0`（今天）但当天该时刻已过，实际响铃日期也与文案宣称不符。
  - 兼容边界：既有锁定仪器测试 `DeviceBridgeInstrumentedTest`（`bridgeBuildsAlarmCalendarAndOpenAppIntentsCorrectly`）明确断言 `dayOffset=1` alarm 仍发出 `ACTION_SET_ALARM` 且 `EXTRA_HOUR`/`EXTRA_MINUTES` 为请求值（只断言 Intent 字段，不查返回文案）。因此本轮**保持 `AlarmClock` Intent 字段构造与 `method="calendar"` 分支逐字节不变**，仅修 `alarm` 返回文案的诚实性。
  - 修复：`alarm` 分支用 `computeTargetTimeMillis(now, hour, minute, dayOffset = null, zone)` 计算系统闹钟真实的下一次触发时刻 `alarmTriggerMillis` 与 `alarmLabel`（对 `dayOffset = null` 自动顺延场景与原 `label` 完全一致）；比较 `targetMillis` 请求日期与 `alarmTriggerMillis` 实际触发日期，不一致时（如 `dayOffset=1` 而今日该时刻尚未到、或 `dayOffset>=2` 多天后、或 `dayOffset=0` 今日时刻已过）在返回文案后附上说明（明确写出系统闹钟「不支持指定日期」、实际触发日期时间 `$alarmLabel` 与请求 `dayOffset` 对应日期，请用户在时钟 App 核对）。
- **正式 TDD（纯测试仪器 RED，RED 前生产代码 0 改动、无需新钩子）**：
  - 新仪器测试 `DeviceAlarmDayOffsetHonestyRedTest` 4 项（用 `DeviceBridge` 公开构造注入记录型 `launcher`，绝不真实启动系统时钟）：M1（动态取今天还未到的时刻配 `dayOffset=1`，断言返回 `label` 是真实下一次日期且含「不支持指定日期」，同时断言 Intent `hour`/`minute` 不变）、M2（`dayOffset=2` 与 `12:00` 固定组合，全时段无时间依赖地断言标签为下一次 `12:00` 且披露限制）在旧代码上失败为纯 `java.lang.AssertionError`（实测栈头：文案宣称 `01月02日 18:00` 而实际下一次为 `01月01日 18:00`；宣称 `01月03日 12:00` 而实际为 `01月02日 12:00`）。M3（日历 `method="calendar"` 保留明确 `dayOffset` 日期与开始时间、30 分钟时长）与 M4（`dayOffset=null` 自动顺延标签与原一致、不带多余警告）为正对照通过。共运行 4 项、失败 2 项、通过 2 项、0 错误/崩溃。
  - 锁定测试文件 SHA-256 = `a95d728b8b53d27b9ff1cc6430e8f426a8a4788eec5aa75b4bb768aabd3b287b`，4 个方法块 SHA-256 在 RED 与 GREEN 间逐字节不变。
- **GREEN 与回归实测**：锁定新类 **4/4 × 3 个独立进程**（每次前 `pm clear` 断言 `Success`）全部通过，测试 SHA 不变。既有设备回归：`com.example.dalyoko.harness.DeviceBridgeInstrumentedTest` 6/6、`com.example.dalyoko.harness.AgW4DeviceRedTest` 5/5、`com.example.dalyoko.harness.AgW4SeamGreenTest` 3/3（其中原锁定 `DeviceBridgeInstrumentedTest` 全类原样全过），共 **14/14** 项全部通过。分支全量 JVM **422 项（0 失败、0 错误、2 跳过，87 套件）**、`lintDebug` 0 Error、隔离构建全部通过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C13 -->

---

## 14. 追加第十四轮 C14 更新（本节为最新分支代码提交与测试结果）

- **C14 修复提交（分支代码 tip）**：`abfe369855754472430e4baab1596379009b5194`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/abfe369855754472430e4baab1596379009b5194 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实 CSV 解析与格式验收误判（C14：试做 CSV 校验吞入闭合引号后垃圾字符、误删末列引号内回车、漏掉 EOF 空引号记录）**：
  - 影响面：`TrialFormatChecks.parseCsvRecords` 唯一生产调用方是同文件 `verifyNonPdf` 的 `CSV` 分支（返回「CSV 格式检查通过 / CSV 引号未闭合或引号格式非法」），被 `TrialManager` 分支修改文件验证（直接决定 `LEVEL_PASS`/`LEVEL_FAIL`）与 `TrialResultCardGenerator` 结果卡 CSV 有效性检查调用。
  - 根因①（闭合引号后缺状态，垃圾字符被静默拼入字段）：旧循环只有 `inQuotes` 一个布尔值，闭合引号后非引号普通字符直接走 `else -> cell.append(ch)`。结果 `"a"b,1` 被解析成字段 `ab` 并判 CSV 格式通过，`"甲"尾巴` 被判格式合法（与报错文案「引号格式非法」的严格定位矛盾）；空引号 `""` 闭合后 `cell` 仍为空，紧跟的 `x` 也被拼成 `x`。闭合后 `"a" ,1`（引号后空格再逗号）同样把空格并入字段值。
  - 根因②（末列引号内真实回车被误删，同值不同列不一致）：换行与 EOF 分支对整格字符串无条件 `.removeSuffix(CR)`，意图剥离 CRLF 行尾的回车，但行尾 CR 在旧代码里已被混入 `cell`，导致末列若是闭合引号字段且内容本身以 CR（0x0D）结尾（如 `"尾行" + CR + "` 后接 LF），引号内内容末尾的 CR 被删掉；而同一个值放在非末列走逗号分支不删 CR，造成同值不同列解析结果不同。
  - 根因③（引号外孤立 CR 行分隔被拼进字段）与根因④（EOF 空引号记录丢失）：引号外孤立 CR（CR-only 行分隔）落入 `else` 拼入字段内部，`a,b`+CR+`1,2`+CR 被解析成单行 3 列（`["a", "b" + CR + "1", "2"]`）而误报列数不一致；若文本以无尾换行的空引号 `""` 结尾且前一行刚结束（`curRow` 与 `cell` 均空、旧 `if` 条件不含引号状态），最后一行记录整行漏掉（`"h"`+LF+`""` 只解析出 1 行而非 2 行）。
  - 修复（只改 `parseCsvRecords` 函数体，其余 CSV/MD/JSON/TXT 校验与差异段代码零改动）：新增 `afterClosingQuote` 显式状态与 `endField`/`endRow` 局部函数——闭合引号后置 `afterClosingQuote = true`，此后只允许逗号、LF、CR（自动吞掉紧随的 LF 组成 CRLF）或 EOF，出现任何其他字符（含空格、字母、再次出现的引号）立即 `return null`；引号内所有字符（含 CR、CRLF、双写转义引号）原样追加到 `cell`，`endField` 绝不再做 `removeSuffix`；引号外 LF 与 CR 统一作为行结束（兼容 CRLF/LF/CR 三种换行）；EOF 收尾条件加入 `afterClosingQuote`，保证末尾空引号记录不丢。完全空白的物理行仍按原有 1 空字段行处理（列数与表头不符仍拒绝），不改变既有空行严格度与既有全部 CSV 测试契约。
- **正式 TDD（纯测试 JVM RED v2，RED 前生产代码 `git diff --quiet` 0 改动）**：
  - 正式生效的 RED（v2）：新 JVM 测试 `TrialFormatCsvQuoteStateRedTest` 4 项中 M1（闭合引号后接文字/空格/`""` 后接字一律 `null`，且 `verifyNonPdf` 判格式不通过）、M2（末列引号内末尾 CR 在换行后与 EOF 两种结尾下均完整保留，同值在首列也一致保留）、M3（孤立 CR 行分隔解析为两行两列并通过门禁、CRLF/LF 混合换行正常、EOF 无尾换行空引号行保留且报告 2 行 × 1 列）在旧代码上失败为纯断言失败（M1/M3 为 `java.lang.AssertionError`，M2 为 `org.junit.ComparisonFailure`；实测失败信息：M1 `expected null, but was:<[[ab, 1]]>`、M3 `expected:<[[a, b], [1, 2]]> but was:<[[a, b + CR + 1, 2]]>`、M2 精确暴露末列 CR 丢失），M4 正对照（标准含逗号引号、双写转义引号 `""`、CRLF 引号内多行字段、未闭合引号拒绝、非引号字段内引号拒绝、`markdownToCsv` 产物自检通过共 6 条断言，旧代码与修复后均成立）通过。共 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `9ddcb0fa52e4afba86225ed1a4be374827504ff204ef694a987476c746fc9b51`，4 个测试方法块 SHA-256 在正式 RED v2 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `TrialSegmentCodecTest`、`TrialFormatFenceStateRedTest`（C12 锁定类原样全过）、`CsvFormulaSafetyTest` 全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **426 项（0 失败、0 错误、2 跳过，88 套件）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`TrialV71SafetyInstrumentedTest` 14/14、`V7AcceptanceInstrumentedTest` 4/4、`TrialV72DataIntegrityInstrumentedTest` 8/8，共 **26/26** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露（测试行下标笔误修正 v1→v2，全部留痕）**：
  - 测试行下标笔误修正（v1→v2）全流程留痕（全部 assert 断言期望值零删改、不放宽）：首轮 RED v1 在旧生产代码上运行 4 项、3 项纯断言失败、1 项正对照通过、0 error，测试文件 SHA-256 = 92a0fa50150a08ebefd4529103023f8be76f23ac699425e2f67dd7dbdc4d6a46；但检查发现 M2（c14QuotedTrailingCarriageReturnInLastColumnPreserved）在旧代码上报的是 expected:<[a\r, 1]> but was:<[k, v]>——作者把含表头 k,v 的返回列表第 0 行（表头）误当成第一条数据行，M2 前两条 assertEquals 写成了 rows!![0] 与 rows[1][1]（应为数据行 rows!![1] 与末行 rows[2][1]，同方法第三条完整列表断言本来就含表头行是正确的，atEof 两行列表下标也没错）。处理：备份 v1 测试文件（test-v1-off-by-one.kt，已校验 SHA 等于 v1 记录值）、v1 verified-red 摘要（verified-red-v1-index-mistake.json）与首轮日志（red-v1-jvm-gradle-index-mistake.log），仅用 Edit 把这两处行下标 [0]→[1]、[1][1]→[2][1] 改正（diff 核对全文件仅这两行变化，所有期望值字符串、M1/M3/M4 方法块完全未动），并在 git diff --quiet 确认生产代码仍 0 改动的干净基线上重跑正式纯测试 RED v2：4 项中 M1/M3 为纯 java.lang.AssertionError（expected null, but was:<[[ab, 1]]>；expected:<[[a, b], [1, 2]]> but was:<[[a, b\r1, 2]]>），M2 精确暴露目标缺陷 org.junit.ComparisonFailure（expected:<尾行[\r]> but was:<尾行[]>，末列引号内 \r 被删），M4 正对照 6 条断言全过。正式锁定 v2 测试文件 SHA-256 = 9ddcb0fa52e4afba86225ed1a4be374827504ff204ef694a987476c746fc9b51 并进入 GREEN。

<!-- CONT-DEBUG-DOCS:C14 -->

---

## 15. 追加第十五轮 C15 更新（本节为最新分支代码提交与测试结果）

- **C15 修复提交（分支代码 tip）**：`f098aac3b5d5cb027bb3d12c585158fad4b41ba0`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/f098aac3b5d5cb027bb3d12c585158fad4b41ba0 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实长任务上下文压缩丢工具调用与预热缓存陈旧复用（C15：/compact 摘要输入丢掉工具名与参数，sourceHash 又不含 toolCallsJson）**：
  - 根因①（全量覆盖压缩转写丢工具调用）：`ChatViewModel.summarizeCompactTranscript`（手动 `/compact`）与 `maybeStartPrewarm`（后台预热）都调用 `ContextCompactor.buildFullCoverageChunks` 构造送审摘要模型的输入。代码给带 `toolCallsJson` 的助手消息打上「【助手（请求工具）】」标签，分片头写着「按时间顺序覆盖全部对话，无中段省略」，`SYSTEM_PROMPT` 要求保留文件路径、函数名、具体参数与已达成决策；但取正文 `raw` 只看 `msg.content`（`TOOL` 取 content，其余仅当 `content.isNotBlank()` 才取 content，否则 `continue`）——而 `TaskCoordinator` 落库工具调用助手消息时 `content = msg.content` 常为 `""`、`toolCallsJson` 非空：于是纯工具调用助手消息**整条消失**，正文非空+工具调用的消息**只留文字、丢掉工具名与参数**。摘要模型只看到孤立的「【助手（请求工具）】」（若有文字）和后续「【工具结果】」，不知道调了什么工具、改了哪个路径、传了什么参数。同源问题也存在于 `buildTranscript`。
  - 根因②（预热源哈希漏 `toolCallsJson` 且分隔符拼接无长度前缀）：`compactContext` 复用预热摘要前调 `canReusePrewarmedSummary`，其中核对 `entry.sourceHash == transcriptSourceHash(path)` 与 `coveredMessageIds`。旧 `transcriptSourceHash` 只喂入 `id|role|content` 拼接串：当某条助手消息 `content` 仍为空而 `toolCallsJson` 后来填入/变化时（`id` 不变），哈希不变、`coveredMessageIds` 也不变，预热缓存被误判可复用，直接拿「没看过工具调用」的旧摘要当最终摘要并跳过一次新摘要；同时无长度前缀的竖线+换行拼接允许单条 content 内含换行构造与两条消息完全相同的哈希输入字节流（边界移位碰撞）。
  - 修复（只改 `ContextCompactor.kt`）：新增私有 `toolCallsBodyText` 与 `messageBodyText`——`TOOL` 仍取 `content`；非 `TOOL` 消息把非空 `content` 与工具调用文本（`decodeToolCalls` 非空时按 `[工具调用 i] 工具名 参数：argumentsJson` 逐行渲染，`argumentsError` 非空时附上；空列表 `[]` 或空白视为无调用；非空但解码失败返回空的原始 JSON 原样保留不静默丢数据）合并，二者皆空才跳过；`buildFullCoverageChunks` 与 `buildTranscript` 统一改用它取正文（超长仍走原 `sliceMax` 窗口分片，分片长度上限不变；**无工具调用的普通文本消息输出逐字不变**，空白正文无调用消息仍跳过，空数组 `[]` 不制造假工具块）。`transcriptSourceHash` 改为对 `id`、`role`、`content`、`toolCallsJson.orEmpty()`、`status` 五个字段分别以 `UTF-8 字节长度:` 前缀 framing 后更新 SHA-256。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮即干净通过）**：
  - 新 JVM 测试 `ContextCompactorToolCallCoverageRedTest` 4 项：M1（`content` 为空、`toolCallsJson` 含 `files_edit` 纯工具调用消息，断言分片含 `files_edit` 与新参数值 `1.56`——实测旧代码分片直接从用户话跳到 `【工具结果】`，中间工具调用整条不见）、M2（文字+双工具调用混合消息，断言 `mercury_notes.md`、`HgI2 晶体结构 参数` 同时进入分片与 `buildTranscript`——实测旧代码只有「【助手（请求工具）】 我先读取目标文件再检索参数」，工具名与参数全无）与 M3（同 id、同空 content 仅补 `toolCallsJson` 时 `sourceHash` 必须变化、`canReusePrewarmedSummary` 必须拒绝复用，以及单条 content 含换行构造的两条消息边界移位哈希不得碰撞）在旧代码上全部纯 `java.lang.AssertionError` 失败（M3 实测报 `Actual: dd548ec2…` 哈希与修改前完全相同）；M4 正对照（纯文本分片格式逐字不变、`buildTranscript` 跳过空白助手文本、同路径预热缓存可复用/改文字不可复用/非全量覆盖不可复用共 8 条断言）通过。共 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `4ea508f3d4a5c6baf218e2301a5cf98bb7d889c1188f7ae64da0921ce1566935`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `AgentPlanFeaturesTest`、`V83ContextIntegrityJvmTest`（Bug 45 百万字全量覆盖）、`V84PureLogicJvmTest`（预热复用规则）、`AgentLoopV3Test` 全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **430 项（0 失败、0 错误、2 跳过，89 套件）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`PermissionAndCompactInstrumentedTest` 4/4、`V84PrewarmCoverageInstrumentedTest` 3/3、`V86DeepSeekImportRepairInstrumentedTest` 3/3，共 **10/10** 项全过（其中 `V84PrewarmCoverageInstrumentedTest` 注入的是离线假 `ModelProvider` `sk-synthetic-offline-fake`，零真实付费 API 调用）。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C15 -->

---

## 16. 追加第十六轮 C16 更新（本节为最新分支代码提交与测试结果）

- **C16 修复提交（分支代码 tip）**：`cb17d986fa8e00e0456ae4f24e9c46db2a73916b`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/cb17d986fa8e00e0456ae4f24e9c46db2a73916b ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实 DOCX 模板导出页面设置错配与坏 XML 缺陷（C16：多节模板抓错第一个段落分节符 sectPr，且裸拷字符串丢失根节点命名空间声明）**：
  - 影响面：`DocxCodec.markdownToDocx(markdown, output, templateDocx)` 支持拿既有 Word 文档作模板导出（保留模板 ZIP 内样式、图片与页面设置 `sectPr`），被文档工坊模板导出调用。
  - 根因①（正则取「第一个」`<w:sectPr>` 而非 `<w:body>` 最终直属 `sectPr`）：OOXML 多节文档中，前面各节的页面设置放在段落属性的 `<w:pPr><w:sectPr>…</w:sectPr></w:pPr>` 里（如封面纵向节、中间横向节的分节符），只有最终一节的 `sectPr` 是 `<w:body>` 直属子元素。旧 `extractSectPr` 用 `Regex("<w:sectPr…")` 在模板 `document.xml` 原始字符串上 `find` 第一个匹配——抓到的是第一个段落级分节符。结果只要模板前面某节是纵向 A4、最终节是横向或不同页边距，用该模板导出的新文档纸张宽高/方向与页边距就被错套成前面那一节（实测 RED：最终节 `w:left=3333` 被导成 `1111`；前节横向 `1444`、最终节纵向 `2555` 被导成 `1444` 且纸宽 `16838` 而非 `11906`）。
  - 根因②（裸拷 XML 子串丢失根节点命名空间声明 → 导出文件不良构打不开）：旧函数原样返回正则匹配到的 `<w:sectPr>…</w:sectPr>` 字符串片段。模板 `<w:sectPr>` 内若用到在模板根节点 `<w:document>` 上声明的扩展命名空间前缀（如 `w14`/`w15`/`mc` 或其他自定义扩展前缀，靠 XML 作用域继承在模板内完全合法），而 `markdownToDocx` 拼新文档时根节点只写了 `xmlns:w` 和 `xmlns:r`——裸拷片段不带该前缀声明，导致导出的 `word/document.xml` 出现未绑定前缀（unbound prefix）**不是良构 XML**，Word 打开直接报文件损坏。旧提取还未走类内已有的安全 `parseXml`（XXE/DOCTYPE 加固），只处理字符串。
  - 修复（只改 `extractSectPr` 及其唯一调用处两行）：`extractSectPr` 改收 `ByteArray`，用本类既有加固 `parseXml` 解析模板 `word/document.xml`；优先收集 `<w:body>` 直属子元素中 `localName == "sectPr"` 的最后一个（OOXML 最终节属性标准位置；无直属时才回退全文档最后一个 `sectPr`），用开启 `FEATURE_SECURE_PROCESSING` 的 `Transformer`（`OMIT_XML_DECLARATION="yes"`）把该 DOM 元素序列化为独立 XML 片段——命名空间声明自动随片段内联携带，根除前缀未绑定坏 XML；无 `sectPr` 仍返回 `null` 走 `DEFAULT_SECTPR`。模板其他条目复制与 `.rels` 关系逻辑零改动。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 即干净通过）**：
  - 新 JVM 测试 `DocxTemplateSectPrSelectionRedTest` 4 项：M1（两个段落级 `pPr/sectPr` + 最终 body 直属 `sectPr`，断言导出 body 直属 `sectPr` 的 `left=3333`、纸宽 `16838`、纸高 `11906`——实测旧代码得 `left=1111`，纯 `org.junit.ComparisonFailure`）、M2（前段落分节横向 `left=1444`、最终 body 节纵向 `left=2555`，断言导出最终节为纵向 `11906×16838`、`left=2555`——实测旧代码得 `left=1444`，纯 `ComparisonFailure`）与 M3（`sectPr` 内子元素使用只在模板根 `<w:document>` 声明的 `ext9` 命名空间前缀，断言导出 `document.xml` 是良构 XML 且 `left=3777`——实测旧代码导出文件解析失败「元素 ext9:marker 的前缀 ext9 未绑定」，测试包装为纯 `java.lang.AssertionError`）；M4 正对照（无模板默认 A4/1440 页边距、单节自定义 `left=2100` 模板往返、无 `sectPr` 模板回退 `DEFAULT_SECTPR` 等全部断言，旧代码与修复后均成立）通过。共 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `8c128df1ef2ef17dbe1e225377b1c4b1be5f5a68cb86c637f9377a715736e8d1`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `DocxAndMarkdownEditingTest`（含原 `templateDocxKeepsOriginalBinaryEntriesStylesAndSectPr` 的 `w:left` 子串断言）、C2 锁定类 `DocxTemplateRelUniqueRedJvmTest`（原样未动全过）、`AgW1DocAndSanitizerRedJvmTest` 全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **434 项（0 失败、0 错误、2 跳过，90 套件）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`，覆盖 Android 平台 XML/Transformer 栈）：`DocumentEngineInstrumentedTest` 3/3、`AgW1DocxAndroidParserSeamTest` 2/2、`DocumentStudioInstrumentedTest` 2/2，共 **7/7** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：正式 RED 与 GREEN 均一次通过、测试 SHA 与 4 个方法块 SHA 全程未变（零失败测试轮，`disclosures = []`）。另透明说明：正式 RED 之前的纯本地 `precheck`（只读文件、不启动任何 Gradle 构建或测试）曾提示测试文件含 3 处普通 LF 字符串反斜杠，随即用 Edit 改为字符插值后通过 `precheck` 再跑正式 RED。

<!-- CONT-DEBUG-DOCS:C16 -->

---

## 17. 追加第十七轮 C17 更新（本节为最新分支代码提交与测试结果）

- **C17 修复提交（分支代码 tip）**：`cc7799798f4d67693371995fc8429a2808c73af0`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/cc7799798f4d67693371995fc8429a2808c73af0 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实文档工坊行前缀编辑错误（C17：选区尾紧贴换行时误改未选中的下一行，H1/H2 在另一级标题上叠字）**：
  - 影响面：`DocumentStudioScreen` 的 H1（`# `）、H2（`## `）、列表（`- `）、编号（`ordered=true`）、任务（`- [ ] `）、引用（`> `）按钮全部调用 `MarkdownEditing.toggleLinePrefix(content, selectionStart, selectionEnd, ...)` 直接改用户文档正文。
  - 根因①（选区终点在行首换行边界时的 off-by-one）：原代码 `rawEnd = text.indexOf('\n', e)`——在半开区间 `[s, e)` 语义下，用户只选中第一行连同换行符（`e` 恰好是下一行行首、下一行字符根本不在选区内）时，从 `e` 向后找下一个换行符会把**未选中的下一行**也圈进 `block`。实测 RED：`"a`+换行+`b`+换行+`c"` 选 `[0, 2)` 点列表得到 `"- a`+换行+`- b`+换行+`c"`（`b` 未被选中却被加 `- `）。更糟的连锁后果：选中 `"# 标题"` 加换行点 H1 想取消标题时，下一行普通文字也被圈进来使 `lines.all { startsWith("# ") }` 变成 false，于是给已选中的标题行**再加一层** `# `、给未选中普通行**新加** `# `（实测 RED 得到 `expected:<[标题 + 换行]普通> but was:<[# # 标题 + 换行 + # ]普通>`）；选中以换行结尾的单行 `"a`+换行`"` 点列表会多出幻影空项目符号 `"- "`；编号列表同理给未选中的下一行编上号。
  - 根因②（标题前缀叠字）：非 `ordered` 分支只判断 `startsWith(prefix)`，对 `"## 二级标题"` 点 H1（`prefix = "# "`）因不以 `"# "` 开头就直接前插，变成 `"# ## 二级标题"`（实测 RED `ComparisonFailure`：`expected:<# []二级标题> but was:<# [## ]二级标题>`）；对 `"# 标题"` 点 H2 同理变 `"## # 标题"`——`parseMarkdown` 渲染出的标题正文里残留字面 `##`。
  - 修复（只改 `toggleLinePrefix` 函数体）：引入 `effEnd = if (e > s && text[e - 1] == '\n') e - 1 else e` 并从 `effEnd` 定位 `lineEnd`——非空选区终点紧贴换行符后时把行尾收在上一个换行符之前，既不碰未选中的下一行，也不会把末尾换行符拆成空行加幻影前缀；**折叠光标（`e == s`）不触发该分支**，光标所在行切换行为与旧代码逐字一致。新增 `headingTargetRegex`（目标前缀本身是 1–6 个 `#` 加空格）与 `existingHeadingRegex`：目标是标题前缀时，全部行已是该标题前缀仍照旧取消前缀；否则已有标题行**替换**原 `#` 标记为目标级别、普通行加前缀（H2 点 H1 得 `# 二级标题`）。`ordered` 分支、非标题前缀分支、`selectionStart`/`selectionEnd` 计算与其余编辑函数全部保持不变。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 即干净通过）**：
  - 新 JVM 测试 `MarkdownTogglePrefixBoundaryRedTest` 4 项：M1（选区尾紧贴换行不碰下一行、两行选区不误编第三行号、尾换行单行不产生幻影空项目符号——实测旧代码 `- a`+换行+`b` 变成 `- a`+换行+`- b`）、M2（H2 点 H1 替换为 `# 二级标题` 而非叠成 `# ## 二级标题`，另测 H3 点 H2 与混合标题行统一 H1）、M3（选中 `"# 标题"` 加换行点 H1 应取消标题为 `标题` 且选区文本恰为 `标题`，不得把下一行普通文字也改坏）在旧代码上全部纯 `org.junit.ComparisonFailure` 失败；M4 正对照（全选到 EOF 编号加/去、全选列表加/去、折叠光标在第二行行首只切第二行、H1 全文选取消、wrapSelection 不变，旧代码与修复后均成立）通过。共 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `7f8bfd1699f3d47bac94b5a09ed15883f6ba141c210ca76975e3269b858bc4b3`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `DocxAndMarkdownEditingTest`（含原 `toggleLinePrefix` 与 `wrapSelection` 锁定断言）、C16 锁定类 `DocxTemplateSectPrSelectionRedTest`、C2 锁定类 `DocxTemplateRelUniqueRedJvmTest` 全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **438 项（0 失败、0 错误、2 跳过，91 套件）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`DocumentStudioInstrumentedTest` 2/2、`V87Wave2UiPolishInstrumentedTest` 11/11、`DocumentEngineInstrumentedTest` 3/3，共 **16/16** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：正式 RED 与 GREEN 均一次通过、测试 SHA 与 4 个方法块 SHA 全程未变（`disclosures = []`）。另透明说明：正式 RED 前的纯本地 `precheck`（只读文件、0 构建 0 测试执行）发现脚本内 M2 方法名常量与测试文件方法名差一个单词（`StopIteration`），仅改脚本常量字符串对齐测试方法名（未改测试文件一字节）后通过预检并运行正式 RED。

<!-- CONT-DEBUG-DOCS:C17 -->

---

## 18. 追加第十八轮 C18 更新（本节为最新分支代码提交与测试结果）

- **C18 修复提交（分支代码 tip）**：`14a07ee8a5ae9e293c399d0a305ebe5e4812f364`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/14a07ee8a5ae9e293c399d0a305ebe5e4812f364 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的可编辑上下文分段摘要丢工具调用与旧缓存误命中（C18：段摘要模型输入 transcript 缺工具调用、关键词索引搜不到参数文件名，补正文若不升策略版本还会沿用旧 DB 缓存）**：
  - 影响面（与 C15 不同的独立子系统）：C15 修的是 `/compact` 整体转写 `ContextCompactor`；本轮是「可编辑上下文」分段摘要 `ContextSegments.buildSegments`——`ChatViewModel.runEditableCompact` 选中段后把 **`seg.transcript` 直接作为 `userPrompt`** 发给段落要点提炼模型（systemPrompt 明确要求「保留约束数值、结论与文件路径」），离线演示模式的 `summarizeSegmentLocally` 也从 `seg.transcript` 截取；`selectSegmentsForSummary` 的 focus 关键词检索用 `seg.keywords` 与 `seg.transcript`。
  - 根因①（段 transcript 与关键词漏 `toolCallsJson`）：`roleLabel` 对带 `toolCallsJson` 的助手消息专门给了「【助手·工具调用】」标签，`contentVersionOf`（算 `segmentKey`/`nodeKeys`）也已哈希 `toolCallsJson`，但 `emitGroup` 拼正文只看 `m.content`（空则跳过）——纯工具调用助手消息在 `transcript` 中整块消失（`messageIds` 却包含它），带文字的消息只留文字丢工具名与参数；`keywords` 也只从 `it.content` 提取，检索参数文件名搜不到。实测 RED：M1 段正文只有「【用户】…【工具结果】」而没有中间工具调用；M2 段关键词只有 `[背景一]`。
  - 根因②（只补正文不升缓存版本会让旧摘要继续命中）：由于 `contentVersionOf` 本来就包含 `toolCallsJson`，本次把工具调用加进 `transcript` **不会改变 `segmentKey`**。若只改正文不升 `CURRENT_SUMMARY_POLICY_VERSION`，`ChatViewModel` 用 `segmentSummaryCacheKey(..., CURRENT_SUMMARY_POLICY_VERSION)` 查 Room `segment_summary` 表时，修复前写入的「不含工具调用旧摘要」（键里是 `p2`）会继续被命中并跳过重新生成，用户在当前进程内修复形同未生效。
  - 修复（只改 `ContextSegments.kt`）：新增局部 `bodyOf(m)`（`TOOL` 仍取 `content`；助手工具调用 `decodeToolCalls` 成功且非空时逐行渲染「[工具调用] 工具名 参数：argumentsJson」，`[]` 或空白视为无调用，非空但解码失败原样保留原始 JSON；与 `content` 非空部分合并），`emitGroup` 的正文循环与 `keywords` 均改用 `bodyOf`。**滑窗分支（`m.content.length > windowSize`）、分组边界、`messageIds`/`nodeKeys`/`segmentKey`/`sourceSpans` 全部不变**（无工具普通文本输出逐字不变，既有滑窗与分组测试零影响）。`CURRENT_SUMMARY_POLICY_VERSION` 从 `2` 升为 `3`，`segmentSummaryCacheKey` 内嵌 `p3` 段自然隔离旧 `p2` 数据库缓存行——Room schema 零变更、零迁移、不删旧行（仅旧键不再命中）。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 即干净通过）**：
  - 新 JVM 测试 `ContextSegmentsToolCallSummaryRedTest` 4 项：M1（纯工具调用消息所在段的 `transcript` 必须含 `files_write`、参数路径与「【助手·工具调用】」标签，且 `messageIds` 覆盖不变——实测旧代码 `transcript` 缺 `files_write` 整条工具调用，纯 `java.lang.AssertionError`）、M2（`keywords` 含工具参数文件名 token，且按 `focus = "ytterbium"` 选段命中该段且 `transcript` 真含参数值——实测旧代码 `keywords` 仅 `[背景一]`，纯 `AssertionError`）与 M3（策略版本必须 > 2、默认缓存键与显式 v2 键不同，并用真实 `SegmentSummarizer.summarizeWithCache` 模拟 Room 里预置 v2 旧摘要后验证 `cacheHits == 0`、`modelCallsMade == 1` 且新生成摘要含 `files_write`——实测旧代码版本仍为 2 纯 `AssertionError`）；M4 正对照（纯文本段 `transcript` 逐字格式、`messageIds`、`charCount`、`segmentKey` 稳定性、关键词非空，旧代码与修复后均成立）通过。共 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `b8fb9a68587363bbffb04dbae0bdb0a9cb00ce61a24ae95b905511343d0b1891`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `EditableContextEngineTest`、`V83ContextIntegrityJvmTest`（含 Bug 44 滑窗覆盖与关键词一致性）、`V84PureLogicJvmTest`、C15 锁定类 `ContextCompactorToolCallCoverageRedTest`（全部符号引用 `CURRENT_SUMMARY_POLICY_VERSION`）全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **442 项（0 失败、0 错误、2 跳过，92 套件）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`PermissionAndCompactInstrumentedTest` 4/4、`V86SourcePeekAndSummaryListUiInstrumentedTest` 2/2、`V84PrewarmCoverageInstrumentedTest` 3/3，共 **9/9** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C18 -->

---

## 19. 追加第十九轮 C19 更新（本节为最新分支代码提交与测试结果）

- **C19 修复提交（分支代码 tip）**：`f3155584666ecadaf34d9620903e42bd39defa7a`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/f3155584666ecadaf34d9620903e42bd39defa7a ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实错误引导与诊断分类误判（C19：错误文本里任意数字串含 401/402/429/404 子串就被当成对应 HTTP 状态码，`unbalanced` 里的 `balance` 被当成账户余额不足）**：
  - 影响面：`guideForError` 被聊天页错误引导卡（`ChatScreen` 的 `remember(issue) { guideForError(issue) }`，决定给用户显示什么标题、详情与操作按钮）和脱敏诊断报告错误分类（`DiagnosticReportCollector.classifyErrorCategory` 把 `kind` 映射为 `HTTP_401`/`HTTP_429`/`CONTEXT_LENGTH` 等诊断标签）共同调用。
  - 根因①（裸 `contains("401"/"402"/"429"/"404")` 无数字边界，且 401 分支排在上下文超限之前）：只要错误文本任意位置出现连续 `401`/`402`/`429`/`404` 三位数字（哪怕只是更长数字的一部分）就命中对应 HTTP 状态码分支。例如模型上下文超限错误带 token 数 `67401`（或 `tokens=2401`）时内含 `401`，直接进第一个分支被判 `OPEN_API_SETTINGS`「API 密钥无效或未授权（HTTP 401）」并给出「修改密钥」按钮——用户密钥根本没坏却被引导去改 Key，真正需要的「去压缩上下文」被掩盖，诊断报告也错记成 `HTTP_401`（实测 RED `ComparisonFailure`：`expected:<[COMPACT_CONTEXT]> but was:<[OPEN_API_SETTINGS]>`）。同理字节偏移 `1402` 让普通备份读取失败变成「服务商账户余额不足」（实测 RED：`GENERIC` 被判 `BALANCE_INSUFFICIENT`），`max_tokens=14290` 被当成 429 限流，长数字中的 `404` 让普通报错变成模型不可用。同项目 `DiagnosticReportCollector` 自己对 403/5xx 反而用了带边界的正则（`403`/`5xx` 数字边界写法），唯独 `guideForError` 用了裸子串。
  - 根因②（裸 `contains("balance")` 无单词边界）：`"unbalanced"`、`"counterbalance"` 等普通英文单词内部包含 `balance` 四个字母连续子串——如 `"Unbalanced parentheses or brackets in JSON tool arguments"` 参数括号不配对错误被误判 `BALANCE_INSUFFICIENT`「服务商账户余额不足」引导充值/换服务商（实测 RED：`expected:<[GENERIC]> but was:<[BALANCE_INSUFFICIENT]>`）。
  - 修复（只改 `ErrorActionGuide.kt`）：新增文件级预编译正则 `status401Regex`/`status402Regex`/`status404Regex`/`status429Regex`（数字边界：前后不得紧邻数字；兼容 `HTTP 401`、`HTTP/1.1 401`、`code: 401` 等分隔写法，排除 `67401`/`2401`/`1402`/`14290` 内部数字段）与 `balanceWordRegex`（前后不得紧邻英文字母；保留独立 `balance` 与 `insufficient balance`，排除 `unbalanced`/`counterbalance`）。其余文字关键词分支（`unauthorized`、`insufficient_quota`、`余额不足`、`欠费`、`rate limit`、`too many requests` 等）、分类顺序与全部展示文案逐字不变。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 即干净通过）**：
  - 新 JVM 测试 `ErrorGuideStatusBoundaryRedTest` 4 项：M1（上下文超限含 token 数 `67401` 与 `tokens=2401` 必须归 `COMPACT_CONTEXT` 且按钮为「去压缩上下文」——实测旧代码归 `OPEN_API_SETTINGS` 纯 `ComparisonFailure`）、M2（字节偏移 `1402`、`max_tokens=14290` 与 `chunk 14045` 不得误判余额不足/限流/模型不可用——实测旧代码把 `1402` 归 `BALANCE_INSUFFICIENT` 纯 `ComparisonFailure`）与 M3（`Unbalanced parentheses...` 与 `counterbalance` 不得误判欠费——实测旧代码归 `BALANCE_INSUFFICIENT` 纯 `ComparisonFailure`）；M4 正对照（`HTTP 401`、`HTTP/1.1 401`、`HTTP 402`、`HTTP/1.1 402`、`HTTP 429 retry-after: 45` 提取 45、`model ... 404`、上下文超限、ENOSPC、连接重置全部归原类别，旧代码与修复后均成立）通过。共 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `618b180d8777e3250f0ee9cda772b00dbf949b7c9b9c789045641957893292f2`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有错误引导契约测试 `V832GuidesAndStopJvmTest`（含 8 大审查类别与敏感 key 不外泄断言）和 `V861OfflineBenchmarkAndGuideJvmTest` 全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **446 项（0 失败、0 错误、2 跳过，93 套件）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`V832DiagnosticApprovalAndSettingsUiInstrumentedTest` 2/2、`PermissionAndCompactInstrumentedTest` 4/4、`DocumentEngineInstrumentedTest` 3/3，共 **9/9** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：
  - 首次 GREEN 尝试编译失败（0 测试执行，不冒充产品测试失败轮，也不冒充 RED）+ 驱动脚本误读 RED 陈旧 XML（已留痕修正）：正式 RED 本身干净有效（4 项中 M1/M2/M3 共 3 项纯 org.junit.ComparisonFailure 失败、M4 正对照通过、0 error、RED 前生产 0 改动，锁定测试 SHA-256 = 618b180d8777e3250f0ee9cda772b00dbf949b7c9b9c789045641957893292f2）。首次进入 green-push 后，补丁脚本 OLD_404_FRAG 只写了原行三个连续右括号中的前两个（lower.contains("404"))），替换后原行残留的第三个右括号与 NEW_404_FRAG 末尾的右括号叠加成 status404Regex.containsMatchIn(raw)))) 共四个右括号，导致 :app:compileDebugKotlin 报 Syntax error: Expecting '->' 与 Return type mismatch 而编译失败，Gradle 在 compileDebugKotlin 任务即中止，testDebugUnitTest 从未执行（0 测试运行，非产品逻辑失败）。同时驱动脚本在 GREEN 定向测试前没有像 RED 前那样清空 app/build/test-results/testDebugUnitTest/TEST-*.xml，于是编译失败后 parse_class_xml 读到了 RED 阶段残留的同名旧 XML（内容恰为 RED 的 3 个失败），错误地向脚本抛出「修复后 4 项测试失败 3 项」的假象。核查真实 Gradle 日志确认任务停在 compileDebugKotlin FAILED、日志中无 testDebugUnitTest 执行记录；测试文件 SHA-256 与 4 个方法块 SHA-256 经断言核验与 RED 锁定值完全一致（测试代码零改动）。处理：失败真实日志与驱动输出已备份为 logs/cont-debug-c19/green-targeted-jvm-gradle-compile-fail-attempt1.log 和 green-push-driver-compile-fail-attempt1.log；用 Edit 仅删去生产第 36 行多出的一个右括号（其余补丁内容与意图零变化），并在驱动脚本中加入 GREEN 定向 Gradle 调用前清空旧 TEST-*.xml 与生产模型分支行括号数平衡断言（再次防止陈旧 XML 误读）。随后在 RED 锁定测试 SHA 原样未变下重跑完整 GREEN 全链路并全部通过。

<!-- CONT-DEBUG-DOCS:C19 -->

---

## 20. 追加第二十轮 C20 更新（本节为最新分支代码提交与测试结果）

- **C20 修复提交（分支代码 tip）**：`9e273ca730509dc300ff638eadbcfeaa6a91be8d`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/9e273ca730509dc300ff638eadbcfeaa6a91be8d ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实技能 SKILL.md frontmatter 解析错误（C20：块标量内缩进 `---` 提前截断 frontmatter 污染正文、`|` 字面块丢换行、引号内转义不还原）**：
  - 影响面：`SkillFrontmatter.parse` 解析 `skills/<目录>/SKILL.md` 的 `---` frontmatter。`WorkspaceSkills.listSkills` 用它生成技能目录（注入任务上下文 `available-skills`），`loadSkillBody`（被 `skill_read` 工具与技能斜杠命令调用）返回其 `body` 作为模型完整技能指令。
  - 根因①（`trim() == "---"` 把缩进块标量内的 `---` 内容行当结束线）：原代码用 `it.trim() == "---"` 找结束分隔线，要求首尾任意空白后等于 `---`——而 YAML 块标量（如 `description: >-`）内部合法的缩进内容行 `  ---` 经 `trim()` 后也等于 `---`！于是 `endIndex` 落在块标量中间：后续真正的 `name: ...` 行落到假 `endIndex` 之外不再解析（`name` 变 `null`），块内 `---` 之后的剩余描述与后续 frontmatter 键连同残留 `---` 全被算进 `body`。实测 RED：含缩进 `  ---` 行的输入 `name` 期望 `demo-skill` 实际为 `null`（M1 纯 `AssertionError`），修复前 `body` 里还会混入 `name: demo-skill` 与多余 `---`，通过 `skill_read` 直接污染喂给模型的技能说明。
  - 根因②（`|` 字面块与 `>` 折叠块混为一谈）：`rawValue` 为 `|` 或 `|-` 时原代码和 `>`/`>-` 走同一分支用空格拼接非空行——YAML 字面块 `|` 应保留行间换行（内容行换行变空格导致多行列表/多行约束被压成一坨）。实测 RED：期望三行用换行连接，实际为单行空格连接（`ComparisonFailure`）。
  - 根因③（`unquote` 不处理转义）：双引号值只去掉首尾 `"`，内里的 `"` 和 `\` 原样保留反斜杠（如 `description: "用于计算 \"N4\" 构型"` 解析后仍带反斜杠）；单引号值里的 `''` 转义单引号也不还原为 `'`。实测 RED：`expected` 为干净引号而 `actual` 含反斜杠 `\"`（`ComparisonFailure`）。
  - 修复（只改 `WorkspaceSkills.kt` 内 `SkillFrontmatter`）：frontmatter 起始与结束 `---` 行都要求顶格（首字符不是空格/制表符，允许尾部空白；保留 BOM 去除与 CRLF/CR 归一），缩进块内 `  ---` 不再截断；块标量按 `rawValue.startsWith("|")` 区分连接符——`|` 族用换行符连接非空内容行、`>` 族继续用单个空格折叠（原有 `>-` 锁定测试逐字通过，块内空白行折叠方式沿用原有简化规则未扩大改动）；`unquote` 双引号用逐字符扫描把 `\"` 还原为 `"`、`\\` 还原为 `\`（顺序扫描正确处理连续反斜杠边界），单引号把 `''` 替换为 `'`。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 即干净通过）**：
  - 新 JVM 测试 `SkillFrontmatterBoundaryRedTest` 4 项：M1（`description: >-` 内含 `  ---` 缩进行后仍有 `name: demo-skill` 与顶格 `---`，断言 `name` 正确解析、description 含块内三段、body 仅为 `---` 后两行纯正文不含 `name:`）、M2（`|-` 与 `|` 保留三行/两行换行且 `name`/`body` 正确）与 M3（双引号 `\"`/`\\` 与单引号 `''` 正确反转义）在旧代码上分别纯 `AssertionError`/`ComparisonFailure` 失败；M4 正对照（BOM+CRLF+`>-` 折叠与引号冒号与无 frontmatter 与未闭合回退，完全对齐既有锁定测试，旧代码与修复后均成立）通过。共 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `ed933d47e21b360761bd4bbd8582089bf6f6f790cd1c5ba0bada89524c249637`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `WorkspaceSkillsTest`（全部原断言逐字未动）、`V83ContextIntegrityJvmTest`、C18 锁定类 `ContextSegmentsToolCallSummaryRedTest` 全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **450 项（0 失败、0 错误、2 跳过，94 套件）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`WorkspaceSkillsInstrumentedTest` 1/1、`PermissionAndCompactInstrumentedTest` 4/4、`V86SourcePeekAndSummaryListUiInstrumentedTest` 2/2，共 **7/7** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C20 -->

---

## 21. 追加第二十一轮 C21 更新（本节为最新分支代码提交与测试结果）

- **C21 修复提交（分支代码 tip）**：`8af193055ea8e546e4c5e74b8e24998497054ef3`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/8af193055ea8e546e4c5e74b8e24998497054ef3 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实 Slash 斜杠命令识别失败降级问题（C21：CRLF 换行、Tab、全角空格分隔命令与参数时 parse 返回 null，把 / 开头文本当普通消息发给模型）**：
  - 影响面：`ChatScreen` 发送输入（第 632 行 `SlashCommandCatalog.parse(draft, skills)`）用 `parse` 识别 `/compact`、`/permission`、`/plan` 等内置命令以及 `skills/` 本地技能命令；返回 `null` 时输入走普通聊天发送路径。
  - 根因：`parse` 提取命令名写为 `rest.substringBefore(' ').substringBefore('\n')`——只按半角空格和普通换行 LF 截断，漏掉另外三种常见空白分隔：
    1. **Windows CRLF 换行（含粘贴文本）**：输入 `"/compact"`+CRLF+`"请保留 N4 参数"` 时，`substringBefore('\n')` 在 LF 前截断，把 `
` 留在命令名尾部 → `rawName = "compact`+CR+`"`，小写后不等于 `"compact"`，内置与技能查找全部落空返回 `null`；纯 CR 换行（老 Mac 文本）同理。结果本地命令没执行，整段文本被当普通用户消息发给模型（在真实环境下还可能产生本可避免的 API 调用费用）。
    2. **Tab 制表符**：外接键盘或粘贴的命令常用 Tab 分隔（`"/compact`+Tab+`focus"`），`rawName` 把 Tab 连同参数一起吃进命令名 → 返回 `null`。
    3. **中文全角空格 U+3000**：中文输入法处于全角状态时按空格输出的是 `　`（U+3000 表意空格）而不是半角空格——用户敲 `/permission　ask`（命令与全角空格）极难触发本地命令，`substringBefore(' ')` 不认 U+3000 → `rawName` 包含整段 → 返回 `null` 当普通消息发出。技能命令（如 `/chem-lab`+Tab+参数）同样受影响。
  - 修复（只改 `SlashCommands.kt` 一行）：`rawName = rest.takeWhile { !it.isWhitespace() }`——用 Kotlin 标准空白判定（覆盖半角空格、Tab、LF、CR、U+3000 等所有 Unicode 空白）取首个连续非空白 token 作为命令名；后续 `name = rawName.lowercase()`、内置/技能匹配、`args = rest.substring(rawName.length).trim()` 均原样保留（`args` 用原 `rawName.length` 切原 `rest` 并 `trim()`，参数首尾空白正常剥掉且参数内部空格不变）。`matching` 候选过滤逻辑未动。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 即干净通过）**：
  - 新 JVM 测试 `SlashCommandWhitespaceBoundaryRedTest` 4 项：M1（CRLF 与纯 CR 后接参数的 `/compact`/`/plan` 必须解析出命令名 `compact`/`plan` 与正确参数——实测旧代码返回 `null`，纯 `java.lang.AssertionError`）、M2（Tab 与双 Tab 分隔命令参数——实测旧代码返回 `null` 纯 `AssertionError`）与 M3（全角空格 U+3000 分隔内置命令及技能命令 Tab/全角参数——实测旧代码返回 `null` 纯 `AssertionError`）；M4 正对照（普通空格命令、参数首尾空白 trim、同名技能不遮蔽内置、非斜杠/未知命令拒绝、候选列表匹配与 `expandSkillUserPrompt` 不变，旧代码与修复后均成立）通过。共 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `c825f08b8cc39283841e20bf6c716788a19eb08f27e19de0dc4dfac0e8f2e6b2`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `SlashCommandsTest`（全部原断言逐字未动）、`WorkspaceSkillsTest`、C20 锁定类 `SkillFrontmatterBoundaryRedTest` 全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **454 项（0 失败、0 错误、2 跳过，95 套件）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`WorkspaceSkillsInstrumentedTest` 1/1、`PermissionAndCompactInstrumentedTest` 4/4、`V86SourcePeekAndSummaryListUiInstrumentedTest` 2/2，共 **7/7** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C21 -->

---

## 22. 追加第二十二轮 C22 更新（本节为最新分支代码提交与测试结果）

- **C22 修复提交（分支代码 tip）**：`1f2f57f299bd7e834224a7478f55398ac20bcd5b`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/1f2f57f299bd7e834224a7478f55398ac20bcd5b ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的死循环签名深度安全绕过、未捕获栈溢出风险与数值不归一（C22：canonicalToolArgumentsSignature 漏 JsonDepthGuard 且在 runCatching 外递归渲染）**：
  - 调用链与严重度：`AgentEngine` 在两类失败处理路径调用 `canonicalToolArgumentsSignature` 拼死循环检测签名——`recordNonExecLoopFailure`（第 136 行：工具未找到、权限拒绝、参数非法等）与工具执行 `catch (error: Exception)`（第 288 行）。当模型生成嵌套 >64 层的畸形/恶意 `argumentsJson` 时，工具入口 `ToolArguments.parseObject` 的 `JsonDepthGuard` 会抛 `IllegalArgumentException`（`Exception` 子类）被第 284 行 `catch (Exception)` 捕获——随后立刻在同一 catch 块里把这份**刚刚被深度门禁拒绝的超深原始 JSON** 传给 `canonicalToolArgumentsSignature`。
  - 根因①（签名函数漏掉深度门禁，且递归渲染在 `runCatching` 之外）：原实现只在 `runCatching` 里调无深度上限的 `Json.parseToJsonElement(text)`，`renderCanonicalJson(parsed)` 放在 `runCatching` **外面**递归遍历（每层对象/数组都有 `joinToString` lambda 多层栈帧）。后果：>64 层参数直接绕过安全深度策略继续做深递归键排序（实测 RED：深度 65 与深度 501 输入里的未排序键 `z,a`/`m,b` 都被重排成了 `a,z`/`b,m` 输出，而非回退原文，纯 `ComparisonFailure`）；更深处参数若 `parse` 通过而递归 `renderCanonicalJson` 溢出栈，抛出的是 **`StackOverflowError`（`Error` 而非 `Exception`）**——既不被签名函数的 `runCatching` 覆盖（在 `runCatching` 外），也不被 `AgentEngine` 的 `catch (Exception)` 捕获，会直接击穿 Agent 循环协程并可能令 App 进程未捕获崩溃（本应只是记录一次工具参数错误的普通可恢复场景）。项目其它所有 `parseToJsonElement` 入口（`ToolArguments`、`decodeToolCalls`、`UsageParser`、`TrialSegmentCodec` 等）均调用 `JsonDepthGuard`，此处是漏网点。
  - 根因②（数字不归一导致同值参数签名不同）：`renderCanonicalJson` 对数字直接 `el.toString()`——`1` 与 `1.0`、`100` 与 `1e2` 产生不同字符串（实测 RED `expected:<{"limit":100,"ratio":1}> but was:<{"limit":1e2,"ratio":1.0}>`）。模型重试同一失败调用时交替写 `1`/`1.0` 会让「连续相同参数失败」判定被打断（C4 已确立 JSON Schema 数值等价语义，签名层同样应对齐）。
  - 修复（只改 `AgentRuntimeSupport.kt` 的签名与渲染辅助函数块）：`canonicalToolArgumentsSignature` 在**单个 `runCatching`** 内先 `JsonDepthGuard.ensureWithin(text)` 再 `parse + renderCanonicalJson`，任何深度超限、解析或渲染异常统一 `.getOrDefault(text)` 回退原始文本（与原解析失败回退完全一致，`runCatching` 外零递归）；`renderCanonicalJson` 对 `JsonPrimitive` 区分 `isString`（字符串保留带引号原样，字符串 `"1"` 与数字 `1` 签名严格不同）与非字符串数字走 `canonicalNumberOrLiteral`（`BigDecimal(rawNum).stripTrailingZeros().toPlainString()`，`true`/`false`/`null` 与非数值回退 `toString()`）。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 即干净通过）**：
  - 新 JVM 测试 `AgentToolSignatureCanonicalRedTest` 4 项（刻意采用深度 65/501 未排序键 JSON 触发纯字符串 `ComparisonFailure` 而非依赖真实 `StackOverflowError` 抛错，保证 RED 过程本身安全确定）：M1（深度 65 超 `DEFAULT_MAX_DEPTH=64` 须回退原文不做键重排——实测旧代码输出 `z`/`a` 被排成 `a`/`z` 的深串，纯 `ComparisonFailure`）、M2（深度 501 数组包未排序对象与深度 100 对象回退原文——实测旧代码仍深递归排序 `m,b`→`b,m`，纯 `ComparisonFailure`）与 M3（`1`/`1.0`、`100`/`1e2` 等价签名、`1.50`→`1.5`、字符串 `"1"` 与数字 `1` 签名不同——实测旧代码 `1e2`/`1.0` 与 `100`/`1` 不等，纯 `ComparisonFailure`）；M4 正对照（键递归排序、数组顺序保持、损坏 JSON 回退原文、空白参数回退 `{}`、布尔/null 字面量不变，旧代码与修复后均成立）通过。共 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `93f3928b62a6f413dbf1e55c774fee60166735ab2d0147d4db48b991d21d1bf1`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `AgW3RuntimeHooksSeamJvmTest`（`ToolDoomLoopDetector` 原测试）和 C10 锁定类 `AgentToolBudgetAbortRedTest`（直接覆盖 `AgentEngine` 工具异常与预算路径）全部通过（测试 SHA 与方法块 SHA 不变）；分支全量 JVM **458 项（0 失败、0 错误、2 跳过，96 套件）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`AgentClosedLoopInstrumentedTest` 5/5、`HarnessAndQueueBugfixInstrumentedTest` 9/9、`PermissionAndCompactInstrumentedTest` 4/4，共 **18/18** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C22 -->

---

## 23. 追加第二十三轮 C23 更新（本节为最新分支代码提交与测试结果）

- **C23 修复提交（分支代码 tip）**：`776e341584442132bf5656253f7230fa0c46dc99`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/776e341584442132bf5656253f7230fa0c46dc99 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实跨应用打开链接静默降级谎报（C23：`device_open_app` 传链接不可解析或不支持的 path 时只开了应用首页，回复却称「已打开」不提链接未打开）**：
  - 根因：`DeviceBridge.openApp`（`device_open_app` 工具实现，工具描述明确支持可选 `path` 打开 http(s) 链接或 X 私信页）在 `cleanPath` 为 http(s) 链接且 `targeted`（限定目标 App 包名 `ACTION_VIEW`）与 `fallback`（不限包名 `ACTION_VIEW`）两次 `canResolve` 检查都为 false 时，静默跌落到末尾 `launchOnMain(resolved.launchIntent)` 打开应用首页，并返回无附加说明的「已打开 <label>」成功文案——链接根本没打开、只开了首页，工具回复却丝毫不提链接未打开，模型据此向用户谎称已在该应用打开链接（RED M1 实测旧代码仅返回「已打开 测试浏览器App」）。同理当传入非 http(s) 且非 X 私信的不支持 `path`（如 `custompage/123`）时也被静默丢弃、只回「已打开 <label>」（RED M2）；若此时 `resolved.launchIntent` 为 null 抛 `IllegalArgumentException`，错误文案只写「未安装或没有桌面启动入口」完全不包含链接 URL 或链接未打开事实（RED M3）。
  - 兼容边界与修复（非破坏诚实披露，与 C13 同原则）：所有 `Intent` 构造、`canResolve` 判断、成功路径返回文案逐字不变——目标应用可解析或系统浏览器兜底可解析时仍走原分支原样返回；纯打开应用（`path=null`）返回文案逐字不变；X `messages` 私信专属 `xHint` 提示原样保留不重复。仅在三类原先静默丢失 path 的失败/降级路径补充透明说明：http(s) 两次解析均失败时仍回退打开首页（保留可用性），附「未能打开链接 <url>——目标应用与系统均无应用可处理该链接，已尝试打开 <label> 首页」；非 http(s) 且非 `wantsMessages` 的非空 `path` 未使用时附「未使用该 path 参数」说明；`launchIntent` 为空抛出的 `IllegalArgumentException` 消息末尾同样拼上该说明。
- **正式 TDD（纯测试仪器 RED，RED 前生产代码 0 改动、无需新钩子）**：
  - 新仪器测试 `DeviceOpenAppLinkHonestyRedTest` 4 项（用 `DeviceBridge` 公开构造注入记录型 `launcher` 与 `canResolve` 并覆写 `resolvePackage`，绝不真实启动外部应用）：M1（双 `canResolve` 恒 false 传 http 链接，断言返回含「未能打开」、原 URL 与「首页」且只发 1 个 `ACTION_MAIN` Intent）、M2（`canResolve` 恒 true 传 `custompage/123`，断言返回含 path 原文与「未使用该 path 参数」及「首页」）、M3（`launchIntent=null` 且链接不可解析，断言 `IllegalArgumentException` 消息含未打开链接 URL 与「未能打开」）在旧代码上全部失败为纯 `java.lang.AssertionError`。M4（目标可解析链接、系统浏览器兜底链接、`path=null` 纯打开逐字相等、X `messages` 原有 `xHint` 提示四项正对照）通过。共运行 4 项、失败 3 项、通过 1 项、0 崩溃/超时，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `3705f9c8a97665158c092ac92128cfedcadaf168ca6359726fa5cd5862185e21`，4 个方法块 SHA-256 在 RED 与 GREEN 间逐字节不变。
- **GREEN 与回归实测**：锁定新类 **4/4 × 3 个独立进程**（每次前 `pm clear` 断言 `Success`）全部通过，测试 SHA 不变。既有设备回归：`com.example.dalyoko.harness.DeviceBridgeInstrumentedTest` 6/6、`com.example.dalyoko.harness.AgW4SeamGreenTest` 3/3、`com.example.dalyoko.harness.AgW4DeviceRedTest` 5/5，共 **14/14** 项全部通过。分支全量 JVM **458 项（0 失败、0 错误、2 跳过，96 套件）**、`lintDebug` 0 Error、隔离构建全部通过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮 precheck、正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C23 -->

---

## 24. 追加第二十四轮 C24 更新（本节为最新分支代码提交与测试结果）

- **C24 修复提交（分支代码 tip）**：`82c023276deffda91bb562a7b5a08c8f0965f3a5`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/82c023276deffda91bb562a7b5a08c8f0965f3a5 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实 DOCX 列表编号导入语义错误（C24：文档工坊导入 Word 列表出现假圆点、有序字母/罗马列表变无序、多级格式错套、三级列表掉出 Markdown 解析）**：
  - 影响面：`DocxCodec.readToMarkdown` 由文档工坊 `DocumentStudioScreen` 打开 `.docx` 文件调用，把 Word 正文转为 Markdown 供编辑器编辑与 `MarkdownParser` 渲染预览。
  - 根因①（`numId=0` 与 `numFmt=none` 被强加圆点）：OOXML（ECMA-376）规定 `w:numId w:val="0"` 表示当前段落不应用任何编号（覆盖样式继承编号的官方写法），`w:numFmt w:val="none"` 表示不显示任何编号字符；旧代码查不到 `numId=0` 映射回退 `"bullet"`、`fmt="none"` 走 `else` 分支，两者都被强加上 `- ` 变成圆点列表（RED M1：`expected:<[取消编号段落, 无编号格式段落, 普通段落]> but was:<[- 取消编号段落, - 无编号格式段落, 普通段落]>`）。
  - 根因②（有序字母/罗马编号降级为无序圆点 + 只读 0 级格式）：旧代码只把 `decimal` 与非标准值 `lowerNumber` 当作有序列表输出 `"1. "`，`lowerLetter`/`upperLetter`/`lowerRoman`/`upperRoman`/`ordinal` 等标准 OOXML 有序格式全部落入 `else` 变成 `- `；同时 `numbering.xml` 解析只记录 `abstractNum` 下 `ilvl="0"` 的 `numFmt`，段落无论 `ilvl` 是几都套用 0 级格式——实测二级为 `decimal` 而一级为 `bullet` 时二级被渲染成 `"  - 嵌套数字"`（RED M2：`expected:<[1. 字母甲,   1. 嵌套数字]> but was:<[- 字母甲,   - 嵌套数字]>`）。
  - 根因③（`ilvl>=2` 输出 4+ 前导空格导致 App 内掉出列表解析）：旧代码缩进固定 `"  ".repeat(ilvl.coerceIn(0, 5))`，三级列表产生 4 个前导空格；而 App 自身 `MarkdownParser.blockContentStart` 遵循 CommonMark 只接受最多 3 个前导空格（>=4 空格不识别为列表项），导致 Word 三级及以下列表导入后全部变成带原始 `1. `/`- ` 字面符号的普通段落（RED M3 实测第三行 `    1. 三级项` 前导空格为 4）。
  - 修复（只改 `DocxCodec.kt`，不动 `markdownToDocx` 与表格/节属性逻辑）：`abstractNum` 按每个直接 `lvl` 子节点的 `ilvl` 建立 `Map<Int, String>` 逐级 `numFmt` 表；段落优先取本级 `ilvl` 格式、缺失回退 0 级再回退 `bullet`；`numId == "0"` 或 `fmt == "none"` 不输出标记按普通段落输出；标准有序格式集合（含 `lowerLetter` 等）输出 `"1. "` 保持有序语义；列表缩进收敛为 `ilvl > 0` 统一 2 空格（所有层级前导空格 <=3，均可被 `MarkdownParser.parseListItem` 识别为列表项）。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 一次干净通过）**：
  - 新 JVM 测试 `DocxListNumberingSemanticsRedTest` 4 项：M1（`numId=0` 与 `numFmt=none` 不变成圆点）、M2（`lowerLetter` 保持有序 `"1. "` 且二级读自身 `decimal` 格式）、M3（`ilvl=2` 前导空格 <=3 且 `parseMarkdown` 全部解析为 `MarkdownList`、0 个含原始编号的 `MarkdownParagraph`）在旧代码上全部失败为纯 `java.lang.AssertionError`；M4（标准十进制多级列表、圆点列表、H1 标题与普通段落）正对照通过。共运行 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `b491c83a1455cca62bf54e630f2171900c270be9255003fb630d077cfeea61d0`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `DocxAndMarkdownEditingTest`、C2 锁定 `DocxTemplateRelUniqueRedJvmTest`、C16 锁定 `DocxTemplateSectPrSelectionRedTest`、C17 锁定 `MarkdownTogglePrefixBoundaryRedTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **462 项（0 失败、0 错误、2 跳过，97 套件，全量前已清空旧 XML 确保全为本次新结果）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`DocumentEngineInstrumentedTest` 3/3、`AgW1DocxAndroidParserSeamTest` 2/2、`DocumentStudioInstrumentedTest` 2/2，共 **7/7** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：
  - 首次进入 green-push 定向 GREEN 阶段发生生产补丁漏改形参类型导致的纯编译失败（0 测试执行，不冒充 RED、不冒充产品测试失败，测试文件与 4 个方法块 SHA 全程与正式 RED 锁定值逐字节一致）：补丁把 readToMarkdown 内局部变量 numFormats 改为 Map<String, Map<Int, String>> 并更新了调用处，但漏改 paragraphToMarkdown 形参声明 `numFormats: Map<String, String>`，导致 :app:compileDebugKotlin 报 `Argument type mismatch: actual type is 'MutableMap<String, Map<Int, String>>', but 'Map<String, String>' was expected` 并在 30s 后 BUILD FAILED，Gradle 未执行到 testDebugUnitTest（0 个测试运行、0 个新 XML 生成）。本次驱动脚本已在定向 GREEN 前主动清空 app/build/test-results/testDebugUnitTest/TEST-*.xml，因此 parse_class_xml 在缺少新 XML 处立即中止（AssertionError: missing test XML ... (compile failure is not RED or test failure)），未发生类似 C19 的陈旧 RED XML 误读。处理：完整保留并备份首次失败日志为 logs/cont-debug-c24/green-targeted-jvm-gradle-compile-fail-attempt1.log（首轮驱动输出亦保留在后台任务记录），仅用 Edit 将 DocxCodec.kt 第 134 行 paragraphToMarkdown 形参类型改为 `numFormats: Map<String, Map<Int, String>>`（补丁逻辑与测试代码零改动），随后从干净测试 SHA（b491c83a1455cca62bf54e630f2171900c270be9255003fb630d077cfeea61d0）重跑 green-push 全链路。

<!-- CONT-DEBUG-DOCS:C24 -->

---

## 25. 追加第二十五轮 C25 更新（本节为最新分支代码提交与测试结果）

- **C25 修复提交（分支代码 tip）**：`ce97205257daf3705a7003314d0dd1697581e831`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/ce97205257daf3705a7003314d0dd1697581e831 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实 Markdown 行内反斜杠转义失效（C25：聊天 Markdown 中 `\*`、`\_`、`\~`、反引号转义与双反斜杠失效，反斜杠漏字且样式/代码误触发）**：
  - 影响面：`MarkdownInlineParser` 是 `MarkdownParser` 行内解析核心，聊天消息正文、标题、引用块、表格单元格共用。
  - 根因①（`*`/`_` 转义失效且漏反斜杠）：主循环 `if (current == '\\')` 块只处理紧跟 `$` 的特例，遇到 `\*`/`\_` 时直接落到循环底部把反斜杠单字追加进 `plain` 并只前进 1 位；下一轮的 `*`/`_` 未检查是否被转义便进入 `StyleToken` 分支。RED M1 实测输入 `\*a\* 与 \_foo\_` 得到 4 个文本片段，其中 `a\` 和 `foo\` 带 `italic=true` 且夹带多个独立反斜杠片段（`ComparisonFailure`），而不是纯字面文本 `*a* 与 _foo_`。
  - 根因②（反引号转义失效 + 预扫描配对错配）：`` ` `` 分支不查转义，且预扫描 `matchBackticks` 把被转义的反引号也加入 `waiting`/`pairs` 配对表——导致成对转义反引号之间的内容被吞成行内代码、首个转义反引号还抢占后续真正代码段的配对。RED M2 实测 `` \`code\` 与 `real` `` 产出 `MarkdownInlineCode(text=code\)`，`` \`a`b` `` 也输出字面反斜杠 + `CodeToken(a)`。
  - 根因③（波浪号转义/双反斜杠折叠）：`\~~del~~` 中首个 `\` 残留为文本、首个 `~` 落单为文本后剩余 `~` 与后续组成样式（RED M3 实测 `\~~del~~` 产出 `MarkdownPlainText(text=\)` 与 `strikethrough=true` 的 `del`）；双反斜杠 `\\` 在非 `$` 前不折叠成单个字面反斜杠。
  - 修复（只改 `MarkdownParser.kt` 内 `MarkdownInlineParser` 两处，不动块级解析/数学定界/`readLinkAt`/`pairStyles`）：主循环反斜杠块统一按连续反斜杠段 `slashCount` 处理——先把成对 `\\` 折叠为 `slashCount/2` 个字面反斜杠；若余下单个反斜杠（奇数）且紧跟 `$`、`` ` ``、`*`、`_`、`~` 之一则把该字符作为字面字符写入 `plain` 并一次跳过两字符（不再进入样式/代码/公式定界）；若奇数但后跟其它字符或行尾则保留这 1 个反斜杠并把 `index` 移到 `slashEnd`（所有分支 `index` 严格前移无死循环）；偶数则 `index = slashEnd` 让下一字符走原逻辑。`matchBackticks` 同步跳过奇数反斜杠后的 1 个反引号位置，使 `pairs` 只包含未转义反引号段。既有数学契约不变：`\(`c`\)`、`\[`d`\]` 由位于反斜杠块之前的 `mathDelimiterAt` 优先处理，`\$5` 与 `$x\$y$` 内 LaTeX 转义原逻辑保留。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动）**：
  - 正式 RED 4 项：M1（`\*`/`\_` 字面输出无反斜杠无斜体）、M2（成对转义反引号字面化 + `` \`a`b` `` 后续未转义对仍正常配成 `CodeToken("b")`）、M3（`\~~del~~` 无删除线无反斜杠 + `a\\b` 折叠为单个反斜杠）在旧代码上全部失败为纯 `java.lang.AssertionError`（`ComparisonFailure` 子类计数在 failures 中）；M4（粗体/斜体/删除线/行内代码/`$m$` 数学/`\$5` 美元转义及 `\(`c`\)` 数学）正对照通过。共运行 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `73da2f364f2ba8b6fb2ecbffc2269fce1013c0d3d1f31f203107d94418a83d79`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `MarkdownParserTest`、`MarkdownExtendedTest`、C3 锁定 `MarkdownDollarCurrencyRedTest`、C5 锁定 `MarkdownMultiDollarBlockRedTest`、C17 锁定 `MarkdownTogglePrefixBoundaryRedTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **466 项（0 失败、0 错误、2 跳过，98 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`LatexAlignmentTest` 3/3、`LongChatScrollMemoryInstrumentedTest` 1/1、`V86SourcePeekAndSummaryListUiInstrumentedTest` 2/2，共 **6/6** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：
  - 正式 RED 前的第 1 次准备尝试发生测试源码自身纯编译失败（0 测试执行，未产生测试 XML、未运行任何断言，不计入正式 RED，生产代码 git diff --quiet 全程 0 改动）：测试文件用 `bs + bt + ...` 连续拼接两个 Char 变量，触发 Kotlin `Char.plus` 重载解析报错 `Argument type mismatch: actual type is 'Char', but 'Int' was expected`（Docx/Parser 主源码编译通过，compileDebugUnitTestKotlin 在第 23、29 行失败，BUILD FAILED in 54s）。处理：备份失败前 v1 测试文件为 logs/cont-debug-c25/test-v1-compile-fail.kt（实测 v1 SHA-256 = 9cad7d89e59560c63c058e348d864e1cb9ffb1500b2f2743ed97b09d894e19c8）并备份完整 Gradle 日志为 logs/cont-debug-c25/red-v1-compile-fail-attempt1.log；仅用 Edit 将第 23、29 行两处 `= bs + bt +` 改为 `= bs.toString() + bt +`（仅改字符串拼接类型转换，输入的字符内容与全部 assert 期望值逐字未变，M1/M3/M4 方法块未动），随后在同一 0 改动生产基线上重跑 precheck 与正式纯测试 RED。

<!-- CONT-DEBUG-DOCS:C25 -->

---

## 26. 追加第二十六轮 C26 更新（本节为最新分支代码提交与测试结果）

- **C26 修复提交（分支代码 tip）**：`d8e337d9badeb718aa7e84a0e1cbde007398dad2`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/d8e337d9badeb718aa7e84a0e1cbde007398dad2 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实文件检索工具三处缺陷（C26：`files_grep` 字节预算静默丢匹配、`files_glob` 基准目录错配、glob 反斜杠分隔不归一且漏查 `..`）**：
  - 影响面：`FileGrepTool`（`files_grep` 工具）与 `FileGlobTool`（`files_glob` 工具）是 Agent 在工作区查找代码/文档的核心只读工具，`WorkspaceGlob` 是两者共用的 glob 匹配器。
  - 根因①（`files_grep` 超预算单条结果被丢弃且 `nextOffset` 越过未返回项）：字节预算兜底分支在最小摘要仍超 `maxBytes` 时直接 `nextOffset = currentIdx + 1; truncated = true; break@scan` 而未把 `entryStr` 加入 `itemsJson`。结果该页 `returned=0`、`matches=[]`，`nextOffset` 却指向下一索引；下一页 `currentIdx < offset` 判断把从未返回过的该匹配永久跳过（破坏其它所有出口都满足的 `nextOffset == offset + returned` 不变量）。RED M1 实测约 279 字符深路径文件配 `maxBytes=512` 时，第一页 `expected nextOffset=0 (offset+returned) but was:<1>`（旧代码返回 0 条却推进了 `nextOffset` 到 1，继续翻页后两条目标匹配全部漏掉，模型据此误判关键词不存在）。
  - 根因②（`files_glob` 含斜杠 `pattern` 在指定 `path` 基准目录时匹配错相对根）：schema 声明 `pattern` 为「Relative glob such as `**/*.kt` or `docs/*.md`」、`path` 为「Base directory relative to workspace root」，但旧代码用根相对路径 `entry.relativePath` 去匹配 `pattern`。RED M2 实测工作区存在 `src/docs/a.md` 时传 `pattern="docs/*.md", path="src"` 返回 `expected:<[src/docs/a.md]> but was:<[]>`。
  - 根因③（glob 反斜杠不归一、`..` 校验在归一前）：`WorkspaceGlob.toRegex` 不把 `\` 转为 `/`，Windows 风格 glob `docs\*.md` 里的 `\` 被正则转义成字面反斜杠永远匹配不到 `/` 分隔路径（RED M3 实测 `files` 返回 `[]`）；同时 `glob.split('/')` 检查 `..` 在归一前执行，`a\..\b` 单段不等于 `..` 而绕过 `..` 段拒绝。
  - 修复（只改 `FileSearchTools.kt`）：①预算兜底在最小摘要仍超限时仍把已收敛的有界小条目 `entryStr` 加入 `itemsJson` 并累加 `usedBytes`，再设 `nextOffset = currentIdx + 1`（绝不为字节预算静默丢匹配，保持 `nextOffset == offset + returned` 全局成立）；②`files_glob` 计算 `baseRel = ws.canonicalRelativePath(baseDir)` 与 `basePrefix`，含 `/` 的 `pattern` 对剥掉 `basePrefix` 后的 `relToBase` 匹配（返回 `files` 仍为工作区根相对路径不变，无 `/` 按文件名匹配行为不变）；③`toRegex` 入口先 `norm = glob.replace('\\', '/')` 再做全部校验与正则生成（同步归一 `matches` 的斜杠判断、`FileGlobTool` 的 `pattern`/`hasSlash`、`FileGrepTool` 的 `globFilter`/`globHasSlash`）。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动）**：
  - 正式 RED（v2）4 项：M1（预算兜底不丢匹配、`nextOffset == offset + returned`、跨页完整收齐第 1 与第 3 行匹配）、M2（`path="src"` 下 `docs/*.md` 匹配出 `src/docs/a.md`）、M3（反斜杠 glob `docs\*.md` 归一后匹配 `docs/guide.md` 且 `a\..\b` 抛 `IllegalArgumentException`）在旧代码上全部失败为纯 `java.lang.AssertionError`（`ComparisonFailure` 计入 failures）；M4（正斜杠 `**/*.md`、子目录 `*.md` 按文件名匹配、`files_grep` 正常 `limit/offset` 分页与 EOF）正对照通过。共运行 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `5dedecef443f96d8c8f550b5e4ddfe6e7b2b329a5bf60b73fd4598f678d1e605`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `ListFilesRecursiveJvmTest`、`WorkspaceTest`、`AgW3RegexReDoSRedJvmTest`、`AgW3RuntimeHooksSeamJvmTest`、`WorkspaceSkillsTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **470 项（0 失败、0 错误、2 跳过，99 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`AgW3TerminalAndGrepRedTest` 2/2、`FileRollbackInstrumentedTest` 2/2、`ReliableFileUndoInstrumentedTest` 7/7，共 **11/11** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：
  - 首轮 RED（v1）未通过脚本干净门禁（verifiedRed=false，不冒充正式 RED，全程生产代码 git diff --quiet 0 改动）：v1 在旧生产代码上运行 4 项、4 项纯 AssertionError 失败、0 error，M1/M2/M3 三个目标均按预期失败（M1 分页 nextOffset 越过未返回项 expected:<0> but was:<1>；M2 含斜杠 pattern 在 path=src 下未匹配 expected:<[src/docs/a.md]> but was:<[]>；M3 反斜杠 glob 未归一匹配 expected:<[docs/guide.md]> but was:<[]>），但正对照 M4 在测试行 `expected:<[3]> but was:<[1]>` 失败——原因是测试作者在 M4 调用 files_grep 时漏传 `path` 参数（默认搜整个工作区，而工作区里除 notes.txt 外还有 3 个含 alpha 的 .md 文件参与 targetRels.sorted() 排序，导致 offset=1 的第二页取到的是 notes.txt 第 1 行匹配而非预期的 notes.txt 第 3 行匹配）。处理：未删除、未修改任何产品验证断言与期望值，备份 v1 测试文件为 logs/cont-debug-c26/test-v1-m4-path-omitted.kt（已校验 SHA 等于 v1 记录值 b6c85ce324c368aa505ee721b42e4493e4b49bc7e79a164a672434a4be01c211）、v1 verified-red 摘要为 verified-red-v1-not-clean.json、首轮 Gradle 日志为 red-v1-jvm-gradle-4-failed.log；仅用 Edit 在 M4 的 p1 与 p2 两处 files_grep 参数 buildJsonObject 中各新增一行 `put("path", "notes.txt")`（diff -u 核对全文件仅此两行新增，所有 assertEquals/assertTrue 期望行逐字未动，M1/M2/M3 方法块完全未动）。随后在生产代码仍 0 改动的干净状态下重跑 precheck 与正式纯测试 RED v2：4 项中 M1/M2/M3 共 3 项纯 java.lang.AssertionError 失败、M4 正对照通过、0 error，正式锁定 v2 测试文件 SHA-256 = 5dedecef443f96d8c8f550b5e4ddfe6e7b2b329a5bf60b73fd4598f678d1e605 后完成 GREEN。另：precheck 首轮曾在 0 构建 0 测试执行前拦下测试初稿中两处 \n 字面反斜杠，改为 lf 字符拼接（仅字符串构造方式调整，内容字节完全一致）后方进入上述 v1 流程。

<!-- CONT-DEBUG-DOCS:C26 -->

---

## 27. 追加第二十七轮 C27 更新（本节为最新分支代码提交与测试结果）

- **C27 修复提交（分支代码 tip）**：`57432c5ef6fb107c753906da20f10b2f7d549874`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/57432c5ef6fb107c753906da20f10b2f7d549874 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实聊天时间线审批徽章与参数归属错配（C27：UI 显示「本对话允许」或「允许本次」的权限范围与运行时实际放行规则不符）**：
  - 影响面：`Timeline.buildTimelineItems`（`ChatScreen` 时间线唯一数据源）产出 `TimelineToolCall` 供 `ToolCallSection` 显示每次工具调用的审批徽章；权限放行本身由 `TaskCoordinator.approve` 执行，本轮让 UI 展示与运行时实际判定严格一致。
  - 根因①（`conversationApproved` 跨站点/跨风险误报「本对话允许」）：`TaskCoordinator` 第 858–861 行运行时按 `ALLOW_CONVERSATION` 自动放行的前提是工具风险为 `NETWORK`、解析出 `site` 且审批行满足 `decision == ALLOW_CONVERSATION` 且 `scope == "SITE:$site"`（非站点工具在第 906 行把 `ALLOW_CONVERSATION` 降级为 `ALLOW_ONCE`）。而 `buildTimelineItems` 只检查 `toolName` 相同且 `decision == ALLOW_CONVERSATION`：用户只对 A 站点过「本对话允许此站」后，后续模型请求 B 站 URL 时运行时仍会弹窗确认，时间线卡片却已显示「本对话允许」（RED M1 实测仅传 A 站 `SITE:` 行时 B 站调用的 `conversationApproved` 旧代码为 true，`assertFalse` 报 `AssertionError`）。同理非 NETWORK 工具（如 `terminal`）或 `scope="ONCE"` 的 `ALLOW_CONVERSATION` 行也被误标（RED M3 两处 `assertFalse` 均失败）。
  - 根因②（审批行配对回退跨 `argumentsJson` 抢别的参数审批行）：`TimelineToolCall.approval` 决定卡片右上角具体显示「允许本次」「已拒绝」「自动放行」哪个结果。第一遍按 `toolName + argumentsJson` 精确匹配后，第二遍回退只按 `toolName` 在 `runApprovals` 里找未使用行——同 run 中其他参数（或同工具其它 URL）的审批行会被挂到当前参数从未获批的调用上（RED M2 实测同消息两个不同 URL 的 `web_fetch`，第二个 URL `/two` 调用挂到了 URL `/three` 的 `ALLOW_ONCE` 审批行，`expected null, but was:<ApprovalEntity(... argumentsJson=.../three, decision=ALLOW_ONCE ...)>`，`assertNull` 报 `AssertionError`）。
  - 修复（只改 `Timeline.kt` 的 import 与 `buildTimelineItems` 内该段，不改 `TimelineToolCall` 字段签名与工具结果配对）：审批回退改为在 `approvalsByMessage[message.id]` 内继续做 `toolName + argumentsJson` 精确匹配（绝不跨参数错挂，`usedApprovalIds` 仍保证同参数重复调用一对一配对）；`conversationApproved` 改为与运行时逐字一致的判定：`spec?.risk == ToolRisk.NETWORK` 且 `siteOf(call.argumentsJson)` 得到非空 `callSite` 时，要求存在 `toolName` 相同、`decision == "ALLOW_CONVERSATION"` 且 `scope == "SITE:$callSite"` 的审批行才为 true。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 一次干净通过）**：
  - 新 JVM 测试 `TimelineApprovalScopeRedTest` 4 项直接调用 `buildTimelineItems`：M1（仅 A 站白名单时 A 站调用保持 `conversationApproved=true`、B 站调用为 false）、M2（不匹配本调用参数的审批行不挂到本调用，`call1` 仍精确挂到 `ap1`）、M3（非 NETWORK 工具及非 `SITE:` scope 的 `ALLOW_CONVERSATION` 行不算 `conversationApproved`）在旧代码上全部失败为纯 `java.lang.AssertionError`；M4（精确 `AUTO_ALLOW` 审批配对、工具结果配对、`hasIncompleteToolCalls=false` 与纯文本后续答复 `canContinue=true`）正对照通过。共运行 4 项、失败 3 项、通过 1 项、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `8cb3079928476d07532f49dcac3ce428e3aa7f26e38e6ddc04cc0e4740ce1f2f`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 C9 锁定 `TodoPlanResultPairingRedTest`、C7 锁定 `BranchToolLeafVisibilityRedTest`、`HarnessDataTest`、C21 锁定 `SlashCommandWhitespaceBoundaryRedTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **474 项（0 失败、0 错误、2 跳过，100 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`PermissionAndCompactInstrumentedTest` 4/4、`AgentClosedLoopInstrumentedTest` 5/5、`V86SourcePeekAndSummaryListUiInstrumentedTest` 2/2，共 **11/11** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：
  - 首次进入全量 JVM 阶段出现 1 项与本论补丁无关的既有墙钟性能比值基准偶发抖动失败（如实留痕、未改基准测试、未调阈值、未排除测试后重跑）：C27 定向 GREEN（新 4 项 + 4 个相关 JVM 类）已全部通过且锁定测试 SHA 不变后，第一次完整全量 testDebugUnitTest + lintDebug + 隔离构建（日志已完整备份为 logs/cont-debug-c27/green-full-jvm-lint-build-attempt1-bench-timing.log，失败 XML 另存为同目录 AllocationSpeedBenchmarkTest-attempt1-failed.xml.bak）共运行 474 项 / 100 套件，其中 473 项通过（含本轮新测试 4/4 全过、0 error），唯一失败项为既有基准测试 `com.example.dalyoko.harness.AllocationSpeedBenchmarkTest.markdownAstCacheEliminatesRepeatParseMeasured`（第 66 行 `java.lang.AssertionError: 缓存读取应显著快于每次重新解析 AST`，断言条件为 `cachedMs < coldParseMs / 5`）。实测 XML system-out 数值为 `cold30Ms=34.39`（阈值 `coldParseMs/5 ≈ 6.88 ms`）而 `cached300Ms=10.57`（300 次 synchronized LRU map 读总耗时 10.57 ms，均值约 35 µs/次，过程中一次毫秒级线程调度让出/GC 停顿即超出该紧阈值）。因果核查：本轮生产补丁只改 `ui/chat/Timeline.kt` 的 `buildTimelineItems` 审批字段与 `conversationApproved` 表达式，`parseMarkdown` 与 `MarkdownAstCache`（已读源码，简单 synchronized LinkedHashMap LRU，未被本轮改动）的调用链完全不涉及 `Timeline.kt`；该基准在 C25（含 `MarkdownParser` 改动轮）与 C26 全量中均正常通过。处理：保留首轮失败日志与 XML 证据，确认 C27 锁定测试文件 SHA-256（8cb3079928476d07532f49dcac3ce428e3aa7f26e38e6ddc04cc0e4740ce1f2f）与 4 个方法块 SHA 和正式 RED 逐字节一致（测试代码零改动），未修改 `AllocationSpeedBenchmarkTest`、未放宽 `coldParseMs/5` 阈值、未用 `--tests` 排除或跳过该基准，随后完整重跑包含全部 474 项测试的未过滤全量 `testDebugUnitTest` 与 `lintDebug`、隔离构建。重跑结果由下方 green.fullBranchJvm 与对应全量日志 `green-full-jvm-lint-build.log` 给出。

<!-- CONT-DEBUG-DOCS:C27 -->

---

## 28. 追加第二十八轮 C28 更新（本节为最新分支代码提交与测试结果）

- **C28 修复提交（分支代码 tip）**：`5031bd9455a6143b9a907a939aaf22c9b8c00b50`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/5031bd9455a6143b9a907a939aaf22c9b8c00b50 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实成果验收预期文件格式推断与显式格式映射缺陷（C28：`.json`/`.markdown` 被默认成 TXT 纯文本检查、显式写 `Markdown` 变成 `MARKDOWN` 绕过 MD 校验、乱写格式名也存库退化为纯文本通过）**：
  - 影响面：聊天页「成果验收与补缺」弹窗 `RunAcceptanceSheet` 用 `V8BatchParser.parse` 解析用户输入的预期文件行（`路径 | 格式 | 关键词` 或空格分隔），传给 `RunAcceptanceManager.declareExpectations` 入库并驱动 `TrialResultVerifier.checkFile → TrialFormatChecks.verifyNonPdf` 本地格式验收与后续补缺判定。
  - 根因①（`formatOf` 漏 `.json` 与 `.markdown`，与权威 `ExpectedArtifactSpec.formatForPath` 不一致）：`ExpectedArtifactSpec.formatForPath` 明确映射 `.json`→`"JSON"`、`.markdown`/`.md`→`"MD"`，而 `V8BatchParser` 私抄的 `formatOf` 只认 `.md`/`.csv`/`.pdf` 其余一律 `"TXT"`。用户写 `config.json`（留空格式列或空格语法）或 `guide.markdown` 时 `format` 存成 `"TXT"`；`verifyNonPdf` 对非 csv/md/json 一律走末尾「文本 UTF-8 编码检查通过」分支——结果畸形 JSON 和围栏未闭合的 `.markdown` 都被判格式合格（RED M1 `ComparisonFailure`：`JSON 扩展名在留空格式列时应推断为 JSON 而非 TXT expected:<[JSON]> but was:<[TXT]>`）。
  - 根因②（显式格式列直接 `.uppercase()` 不规范化别名、不拒绝未知值）：`|` 语法写 `Markdown` 存成 `"MARKDOWN"`，但 `verifyNonPdf` 的 `isMd` 只认 `f == "md"` 或 `.md`/`.markdown` 后缀，`"markdown"` 不匹配 → `isMd=false` 退化为纯文本通过；拼写错误或不支持值（如 `MARKDOW`、`FOO`）同样原样入库（`declareExpectations` 只 `.uppercase()` 不校验 `format` 白名单），全部退化为纯文本放行。空格语法 `report.md markdown 催化剂` 因 `"MARKDOWN"` 不在旧 `knownFmt` 里，反把 `markdown` 误当成必含内容关键词（RED M2 `ComparisonFailure`：`expected:<M[D]> but was:<M[ARKDOWN]>`）。
  - 修复（只改 `RunAcceptanceSheet.kt` 的 `V8BatchParser` 一个对象）：`formatOf` 直接委托权威 `ExpectedArtifactSpec.formatForPath`（与 `ExpectedArtifactSpec` 默认 `format` 参数完全一致）；新增私有 `normalizeFormat`（大小写不敏感白名单：`MD`/`MARKDOWN`→`MD`、`TXT`/`TEXT`→`TXT`、`CSV`→`CSV`、`PDF`→`PDF`、`JSON`→`JSON`）；`|` 语法格式列留空用 `formatOf` 推断、非空经 `normalizeFormat` 归一且无法识别返回 `null` 拒绝该行；空格语法仅当第 2 个 token 能被 `normalizeFormat` 识别时才视为格式列，否则保持原有「第 2 个 token 为首个关键词、格式按扩展名推断」行为不变。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 一次干净通过）**：
  - 新 JVM 测试 `V8BatchParserFormatRedTest` 3 项：M1（`.json`/`.markdown` 推断为 `JSON`/`MD` 且 `verifyNonPdf` 拒绝畸形 JSON 与未闭合围栏）、M2（显式 `Markdown` 归一为 `MD` 并真正检查围栏、空格语法别名不误作关键词、`FOO`/`MARKDOW` 显式未知格式返回 `null`）在旧代码上失败为纯 `org.junit.ComparisonFailure`；M3（标准 `MD`/`CSV`/`PDF` 管道与空格语法、关键词分割、空行返回 `null`）正对照通过。共运行 **3 项、失败 2 项（精确 M1/M2）、通过 1 项正对照**、0 error，`assertionOnly = true`（本轮只锁定这两个实证根因，不凑第 3 个假失败项）。
  - 锁定测试文件 SHA-256 = `bebf12b79253135d5df75a0fcfc02ac4c2fdcd4a54cad564d26fab1c5a4d3c6c`，3 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 3/3 与既有 `JsonStrictDecoderFuzzTest`、C12 锁定 `TrialFormatFenceStateRedTest`、C14 锁定 `TrialFormatCsvQuoteStateRedTest`、`WorkspaceOutputPathsTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **477 项（0 失败、0 错误、2 跳过，101 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`V8AcceptanceUiInstrumentedTest` 1/1、`V81AcceptanceAndSearchIntegrationTest` 10/10、`TrialV71SafetyInstrumentedTest` 14/14，共 **25/25** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮 precheck、正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C28 -->

---

## 29. 追加第二十九轮 C29 更新（本节为最新分支代码提交与测试结果）

- **C29 修复提交（分支代码 tip）**：`ae0b3d9b4740c312f8d182c2723ba7d4d4463bc5`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/ae0b3d9b4740c312f8d182c2723ba7d4d4463bc5 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实试做 TXT 结果卡纯文本导出破坏缺陷（C29：`markdownToPlainText` 无围栏状态机致代码注释/幂运算/双下划线/竖线被删且语言标签漏成正文，引用内标题与缩进标题残留 `#`，行内代码与词内 `__` 被整行无差别替换破坏）**：
  - 影响面：试做结果卡导出 TXT 的唯一转换函数 `TrialFormatChecks.markdownToPlainText`（`TrialResultCardGenerator.generateCard` 在 `format == TXT` 时直接调用它把分支结果 Markdown 写成 `.txt` 交付文件）。科学计算与编程对话是 App 核心场景，代码与行内代码里的 `**`（幂运算）、`__init__`、`|` 被静默删改会改变事实含义。
  - 根因①（无代码围栏状态机）：旧实现逐行处理，完全不识别 ``` 与 ~~~ 围栏——反引号围栏 ```python 被删掉反引号后把语言标签 `python` 作为孤立正文行漏进 TXT，波浪线围栏 `~~~bash` 整行原样残留；围栏内的代码原文继续被按普通 Markdown 行清洗（`# 注释保留` 变 `注释保留`、`value = a ** b` 变 `value = a  b`、`name = __init__` 变 `name = init`、`left | right` 竖线变空格，RED M1 实测精确复现）。
  - 根因②（引用/标题顺序颠倒且标题正则只认第 0 列 `#`）：先 `replace(mdHeadingPrefixRegex, "")` 再 `removePrefix("> ")`，对 `> # 引用内标题` 先匹配不到行首 `#` 再剥掉 `> `，残留 `# 引用内标题`；嵌套引用 `> > 嵌套引用` 只剥一层残留 `>`；最多 3 前导空格的合法 ATX 标题（`  # 缩进标题`，与 `MarkdownParser.parseHeading`/`blockContentStart` 契约一致）不剥 `#`；空标题 `#` 与分隔线 `---`/`***`/`___` 残留（RED M2 实测 `ComparisonFailure`）。
  - 根因③（行内整行无差别 `String.replace`）：不区分行内代码跨度与正文——`` `a**b` `` 被删成 `ab`、`` `x|y` `` 竖线变空格、`` `__init__` `` 变 `init`、行内代码里的字面 `**加粗**` 也被删星号；词内非强调双下划线标识符 `foo__bar__baz` 被 `replace("__","")` 吞成 `foobarbaz`（RED M3 实测 `AssertionError` 精确复现）。
  - 修复（只改 `TrialSegments.kt` 的 `markdownToPlainText` 并新增私有辅助函数；`parseCsvRecords`、`verifyNonPdf`、`markdownToCsv` 零改动）：①先归一 CRLF/CR 为 LF，引入与 `MarkdownParser.parseFenceOpening`/`isFenceClosing` 一致的围栏状态（0–3 前导空格、反引号围栏信息串含反引号不开围栏、关闭需同字符且长度不小于开启长度且尾部空白）——开启/关闭围栏行不写入正文，围栏内行原样逐字保留；②先循环剥离引用前缀（支持嵌套 `> >` 与 0–3 前导空格），水平分隔线（同 `isHorizontalRule` 规则）跳过不输出，ATX 标题按 0–3 前导空格 + 1–6 个 `#` + 空格/Tab/行尾剥离前缀（空标题输出空行），表格分隔行沿用原 `mdTableDelimRegex` 跳过；③行内扫描按等长反引号串配对行内代码跨度，跨度内部逐字保留（未闭合反引号原样保留），跨度外只删 `**` 与非词内 `__`（两侧均为字母/数字的词内 `__` 保留），`|` 在代码跨度外仍替换为两个空格保持原表格列距习惯，保留 `trimEnd()` 与末尾单个换行输出契约。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 一次干净通过）**：
  - 新 JVM 测试 `TrialPlainTextExportRedTest` 4 项：M1（CRLF 下反引号/波浪线围栏内容逐字保留、语言标签与围栏行不外漏）、M2（引用内标题/嵌套引用/2 空格缩进标题/空标题/三种分隔线）、M3（行内代码 `` `a**b` ``/`` `x|y` ``/`` `__init__` ``/`` `**加粗**` `` 与词内 `foo__bar__baz` 保留）在旧代码上失败为纯 `java.lang.AssertionError`；M4（普通标题/加粗/表格列距/确定性输出及 `markdownToCsv`+`verifyNonPdf` 联动）正对照通过。共运行 **4 项、失败 3 项（精确 M1–M3）、通过 1 项正对照**、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `573a82449e23c70e98b0af0d4abafb03d52a48d0d5ab6e9ea500b1ae95093775`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与既有 `TrialSegmentCodecTest`、`TrialSegmentPropertyTest`、C12 锁定 `TrialFormatFenceStateRedTest`、C14 锁定 `TrialFormatCsvQuoteStateRedTest`、`AllocationSpeedBenchmarkTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **481 项（0 失败、0 错误、2 跳过，102 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`V8AcceptanceUiInstrumentedTest` 1/1、`V81AcceptanceAndSearchIntegrationTest` 10/10、`TrialV71SafetyInstrumentedTest` 14/14，共 **25/25** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮 precheck、正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C29 -->

---

## 30. 追加第三十轮 C30 更新（本节为最新分支代码提交与测试结果）

- **C30 修复提交（分支代码 tip）**：`e0a0dca663396b8aa261f7d07af21d31a5996b7d`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/e0a0dca663396b8aa261f7d07af21d31a5996b7d ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实 DOCX 导入表格边界与代码内容破坏缺陷（C30：表格后普通段落被吞成表格行/相邻两表合并、代码 run 反引号被篡改成单引号、`cleanInline` 误删代码跨度内四星号并压缩代码空格）**：
  - 影响面：文档工坊导入 `.docx` 的 `DocxCodec.readToMarkdown`（`DocumentStudioScreen.loadPdfSource` 等打开 Word 文档转 Markdown 供编辑、预览与再次导出 DOCX/PDF）。导入后正文段落被并入表格或代码命令被改写会直接改变文档语义并在再导出时固化错误。
  - 根因①（`p` 与 `tbl` 一律单换行拼接）：`readToMarkdown` 对 body 子元素 `out.joinToString("\n")`，表格最后一行与紧跟的普通 `<w:p>` 段落之间没有空行。App 自身 `MarkdownParser.parseTable` 会把非空且非块起始的行继续收进表格 → 「表格之后的独立段落」变成第一张表的最后一行数据（首列放段落文字、其余列补空），`MarkdownParagraph` 中消失；两个无间隔 `<w:tbl>` 也并成一张表（RED M1 实测 `paragraphs=[表前说明]`，段落文字落入表格 rows）。
  - 根因②（代码 run 反引号篡改成单引号）：`runToMarkdown` 对等宽代码 run 执行 `` "`" + text.replace("`", "'") + "`" ``，把代码内真实反引号静默改成英文单引号（RED M2 实测 ``val s = `x` + 1`` 变成 `` `val s = 'x' + 1` ``）。
  - 根因③（`cleanInline` 对成品 Markdown 整串无差别替换）：`s.replace("****", "").replace("** **", " ").replace(Regex("[ \\t]{3,}"), "  ")` 本为合并相邻加粗 run 边界，却在已拼好 `` `...` `` 的整串上执行，把行内代码跨度内的字面 `****` 删空、代码对齐 3 空格压成 2 空格（RED M3 实测 `` `a****b   c` `` 变 `` `ab  c` ``）。
  - 修复（只改 `DocxCodec.kt` 三处导入内部实现；`markdownToDocx`/`appendInlines`、`parseXml`、`numbering` 零改动）：①`readToMarkdown` 用 `tableFlags` 标记非空表格块（空 `tbl` 跳过），相邻任一侧为表格块时用 `\n\n` 空行分隔，两侧均为普通 `<w:p>` 时保持单个 `\n`（严格保持 C24 锁定测试 `out.split(lf)` 连续段落/列表无空行契约）；②新增 `wrapCodeSpan(text)`：按文本内最长连续反引号串长度 `maxRun` 取 `maxRun + 1` 个反引号作定界串原样包裹，原文零删改，与 `MarkdownParser.matchBackticks` 等长配对取原始子串规则一致（无内部反引号时仍为单反引号 `` `text` ``）；③`cleanInline` 改为代码跨度感知分段：用 `codeSpanEnd` 按等长反引号串配对找到闭合跨度，跨度内（含定界反引号与内部字符）逐字拷贝，仅对跨度外普通片段执行原三条清理规则，未闭合反引号尾部按普通片段处理。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 一次干净通过）**：
  - 新 JVM 测试 `DocxTableAndCodeImportRedTest` 4 项：M1（表格前后普通段落与相邻两张 `<w:tbl>` 经 `parseMarkdown` 结构核验不被吞/不合并）、M2（含内部反引号的代码 run 导入为双反引号定界且 `parseMarkdown` 还原为精确 `MarkdownInlineCode`）、M3（代码跨度内 `****` 与 3 空格逐字保留）在旧代码上分别失败为纯 `java.lang.AssertionError` / `org.junit.ComparisonFailure`；M4（标准标题/加粗/行内代码/列表/独立表格 `markdownToDocx`→`readToMarkdown` 往返）正对照通过。共运行 **4 项、失败 3 项（精确 M1–M3）、通过 1 项正对照**、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `4ed28157dc2bff61be40b7c93a6d421e5b15b73110944067fefb2a75493f530f`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与 `DocxAndMarkdownEditingTest`、C24 锁定 `DocxListNumberingSemanticsRedTest`、C2 锁定 `DocxTemplateRelUniqueRedJvmTest`、C16 锁定 `DocxTemplateSectPrSelectionRedTest`、C25 锁定 `MarkdownBackslashEscapeRedTest`、C29 锁定 `TrialPlainTextExportRedTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **485 项（0 失败、0 错误、2 跳过，103 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`DocumentEngineInstrumentedTest` 3/3、`AgW1DocxAndroidParserSeamTest` 2/2、`DocumentStudioInstrumentedTest` 2/2，共 **7/7** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮 precheck、正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C30 -->

---

## 31. 追加第三十一轮 C31 更新（本节为最新分支代码提交与测试结果）

- **C31 修复提交（分支代码 tip）**：`87ff23fe88a0ed0c7d6496e408c94244b487c8ff`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/87ff23fe88a0ed0c7d6496e408c94244b487c8ff ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实行内强调配对状态机缺陷（C31：`pairStyles` 遇异种 opener 直接 break 致外层斜体失效且错配内层；混合宽度部分配对累加进单一 `closed`/`opened` 致 `boldDepth` 变负、斜体泄漏到后段普通正文）**：
  - 影响面：聊天正文、标题、引用、表格单元格共用的 `MarkdownInlineParser`（`parseMarkdownInline`）。模型输出中常见的嵌套/未闭合混合强调标记一旦配对失衡，会把后续整段普通文字错误染成斜体或加粗，或把整段渲染成一堆原始星号。
  - 根因①（闭合符找开启符遇不同 marker 直接 `break`）：`pairStyles` 只看 `openStyles.last()`，若栈顶是另一种字符（如外层 `*` 内层 `_` 时栈顶是 `_`），外层闭合 `*` 直接放弃配对。结果 `*foo _bar* baz_` 外层斜体完全失效（RED M1 实测旧输出为 `[PlainText("*foo "), PlainText("bar* baz", italic=true)]`，末尾字面 `_` 也被错误消费）。
  - 根因②（不同宽度配对消耗累加进单一标量再按总和换算深度）：`token.closed` / `token.opened` 只累加星数，不区分每次消耗的是几星；`render` 对总和调一次 `changeEmphasisStyle(used, delta)`。当 `**` 闭合符先后匹配 1 星内层与 1 星外层时，`closed=2` 被当成「一次 2 星闭合」执行 `boldDepth -= 1`（`boldDepth` 变 `-1`）而 `italicDepth` 纹丝不动留在 `2`（RED M2 实测 `后续普通` 被并入 `italic=true` 的 `a b 后续普通`）。反向地 `*a **b* c** 尾段` 中 `**` 开启符累计 `opened=2` 被当成一次 2 星开启，把普通空格和 `c` 错标成 `bold=true`（RED M3 实测 `MarkdownPlainText(" c", bold=true)`）。
  - 修复（只改 `MarkdownParser.kt` 私有 `StyleToken`、`pairStyles` 与 `render` 非 `~` 分支）：①`StyleToken` 新增 `openOps`/`closeOps` 记录每次配对实际消耗的星数序列（原 `opened`/`closed` 总数同步维护供 `unmatched` 计算）；`pairStyles` 改为从栈顶向下按索引扫描找同 `marker` 且剩余容量 > 0 的开启符，配对后清除栈中位于其上方、跨闭合边界的未闭合内层开启符（保持 `opened=0` 作字面输出，不再与后续闭合符跨边界错配）；②`render` 对非 `~` 定界符按 `closeOps` 逐笔 `changeEmphasisStyle(w, -1)` 再输出未配对星数、再按 `openOps` 逐笔 `changeEmphasisStyle(w, 1)`——单一配对 token 序列长度均为 1 且等于原 `opened`/`closed`，故标准与常规嵌套输入输出与旧逻辑完全一致，而多次部分配对按真实宽度结算、结束深度归零不外泄。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 一次干净通过）**：
  - 新 JVM 测试 `MarkdownInlineEmphasisPairingRedTest` 4 项：M1（`*foo _bar* baz_` 与对称 `_foo *bar_ baz*` 外层配对成功、内层未闭合标记作跨度内字面字符）、M2（`**a *b** 后续普通` 后续普通文字斜体深度归零不泄漏）、M3（`*a **b* c** 尾段` 不把后续普通文本误标加粗）在旧代码上全部失败为纯 `java.lang.AssertionError`；M4（标准粗/斜/三颗星/删除线/行内代码与锁定用例 `**bold *italic***`）正对照通过。共运行 **4 项、失败 3 项（精确 M1–M3）、通过 1 项正对照**、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `96861a964d14dd8e5ba8fdb56a529e40a2d05e4c60c936f826fb8471f0c32a13`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与 `MarkdownParserTest`、`MarkdownExtendedTest`、C25 锁定 `MarkdownBackslashEscapeRedTest`、C3 锁定 `MarkdownDollarCurrencyRedTest`、C5 锁定 `MarkdownMultiDollarBlockRedTest`、`DocxAndMarkdownEditingTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **489 项（0 失败、0 错误、2 跳过，104 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`LatexAlignmentTest` 3/3、`LongChatScrollMemoryInstrumentedTest` 1/1、`V86SourcePeekAndSummaryListUiInstrumentedTest` 2/2，共 **6/6** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮 precheck、正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C31 -->

---

## 32. 追加第三十二轮 C32 更新（本节为最新分支代码提交与测试结果）

- **C32 修复提交（分支代码 tip）**：`d4e348a5ba82526164faa7dd5a1e250def360013`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/d4e348a5ba82526164faa7dd5a1e250def360013 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实代码语法高亮词法边界缺陷（C32：Kotlin 嵌套块注释在内层闭合符提前断开、Java 文本块转义引号被当闭合定界、Bash 单引号把反斜杠当转义吞掉真注释）**：
  - 影响面：聊天代码块语法高亮 `CodeHighlighter.highlight`（`MarkdownText` 渲染各语言代码块时调用）。错误的字符串/注释边界会把注释里的代码染成关键字、把字符串后半段当成代码扫描或把整行注释吞进字符串，严重误导阅读者。
  - 根因①（Kotlin 嵌套块注释当非嵌套处理）：`blockComment` 分支对所有语言统一 `code.indexOf("*/", index + 2)` 取第一个 `*/`。Kotlin 语言规范支持块注释嵌套（常用于注释掉本身带注释的代码），外层注释在内层 `*/` 提前结束（RED M1 实测注释 span `end=28` 而正确外层闭合应为 `37`）。Java/C/C++ 按规范不嵌套。
  - 根因②（Java 文本块 `escapeAware` 误传 `false`）：三引号分支只给 `PYTHON` 传 `escapeAware=true`，给 `JAVA` 也传了 `false`（与 Kotlin 原生字符串混为一谈）。JLS 规定 Java 文本块内反斜杠转义有效（写连续三引号需写转义引号 `\"` 开头），忽略转义会把文本块内的转义三引号当闭合定界，导致字符串提前闭合、余下正文变成伪代码/第二段假字符串（RED M2 实测 1 个完整字符串被劈成两个 STRING span `[11,27)` 与 `[36,40)`）。
  - 根因③（Bash 单引号反斜杠被当转义）：`quotedStringEnd` 对所有语言单双引号统一跳过反斜杠加下一字符。Bash 单引号内反斜杠是纯字面字符，字符串应在下一个 `'` 即闭合；跳过该闭合引号使字符串一直吞到换行，把后面真实的 `#` Shell 注释吞进 STRING span（RED M3 实测字符串 `[2,12)` 覆盖整行且 COMMENT span 消失）。
  - 修复（只改 `CodeHighlighter.kt` 内部私有辅助函数与 3 处调用）：①新增 `nestedBlockCommentEnd` 深度计数扫描（`/*` depth++、`*/` depth-- 至 0 或 EOF），`blockComment` 仅对 `LanguageKind.KOTLIN` 使用嵌套扫描，Java/C/CPP 保持原 `indexOf("*/")` 非嵌套行为；②三引号 `escapeAware` 改为 `kind != LanguageKind.KOTLIN`（Kotlin 原生字符串不转义，Java 文本块与 Python 转义感知）；③`quotedStringEnd` 新增 `escapeAware: Boolean = true` 参数，调用处传 `!(kind == LanguageKind.BASH && char == '\'')`——仅 Bash 单引号按字面反斜杠处理，Bash 双引号（双引号内反斜杠双引号仍转义）及其它语言引号保持转义感知不变。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、正式 RED 干净通过；GREEN 定向阶段有 1 次测试夹具期望修正已完整留痕披露）**：
  - 新 JVM 测试 `CodeHighlighterLexerBoundaryRedTest` 4 项：M1（Kotlin 嵌套块注释 span 覆盖到外层闭合 `*/` 且外部代码正常高亮）、M2（Java 文本块内转义引号加两个引号不提前闭合）、M3（Bash 单引号内字面反斜杠不错过闭合引号、真实注释独立成 COMMENT）在旧代码上全部失败为纯 `java.lang.AssertionError`；M4（Kotlin 常规字符串+行注释、Bash 双引号内转义引号保持闭合延后、Java 非嵌套块注释契约）正对照通过。共运行 **4 项、失败 3 项（精确 M1–M3）、通过 1 项正对照**、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `d878e0b5c49f114145fcd87f634a1e07fcac2b4ce71af8fdcc4282ac2eec48f7`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与 `MarkdownExtendedTest`、`MarkdownParserTest`、C31 锁定 `MarkdownInlineEmphasisPairingRedTest`、C25 锁定 `MarkdownBackslashEscapeRedTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **493 项（0 失败、0 错误、2 跳过，105 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`LatexAlignmentTest` 3/3、`DocumentStudioInstrumentedTest` 2/2、`V87Wave2UiPolishInstrumentedTest` 11/11，共 **16/16** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：
  - 首轮正式 RED（v1）本身干净通过（4 项运行、M1/M2/M3 共 3 项纯 java.lang.AssertionError、M4 正对照通过、0 error、生产代码 0 改动，v1 测试文件 SHA-256 = a307b2fd7e636f8b89be7446f0c6babc87b8a1323598d50e8bde1fe79e3334b0）。首次进入 green-push 定向 GREEN 时，补丁已应用后 M1/M3/M4 全部通过，M2 的代码字符串跨度已被生产补丁精确修复为期望的 STRING 跨度（实测输出 [CodeHighlightSpan(start=11, end=39, type=STRING)] 与期望字符串跨度字节一致），但 M2 因测试夹具自身的期望笔误失败：测试作者在输入行首写了普通类名 "String s = " 却期望 CodeHighlightSpan(0, 6, KEYWORD)，而 String 是 Java 类名、本来就不在 CodeHighlighter 的 JAVA_KEYWORDS 关键字表中（旧逻辑与修复后逻辑均不会把 String 高亮为 KEYWORD），修复后实际输出仅 [CodeHighlightSpan(start=11, end=39, type=STRING)] 导致 assertEquals 多出一个 KEYWORD 期望而失败（首次 GREEN 失败发生在定向测试阶段，未进入全量 JVM/设备阶段，未 commit、未 push 任何分支）。处理（严格 v1→v2 夹具修正规程，不修改生产关键字表去迎合错误测试、不削弱字符串主断言）：备份 v1 测试文件为 test-v1-string-not-java-keyword.kt（已校验 SHA-256 与记录值完全一致）、v1 verified-red-summary.json 为 verified-red-v1.json、首轮 RED 日志 red-v1-jvm-gradle.log、首次定向 GREEN 失败日志 green-targeted-jvm-gradle-v1-fixture-fail.log、驱动日志 green-push-driver-v1-fixture-fail.log 与失败 XML v1-failed-targeted-test.xml.bak；用 git checkout HEAD -- 将 CodeHighlighter.kt 生产补丁完整撤回到本轮起点干净 HEAD（git diff --quiet 通过）；仅用 Edit 把 M2 输入前缀字面量 "String s = "（11 字符）替换为 JAVA_KEYWORDS 中真实存在的关键字前缀 "public "（7 字符），未改动任何 assert 行（原 CodeHighlightSpan(0, 6, KEYWORD) 期望行原样保留，public 恰为 6 字母；字符串跨度期望 qStart/qEnd 动态计算保持不变）。脚本 diff 核对确认全文件仅该 1 行发生变化、M1/M3/M4 三个方法块 SHA-256 与 v1 完全相同。随后在生产代码 0 改动（git diff --quiet）的干净基线上重跑 precheck 与正式纯测试 RED v2：4 项运行，M1/M2/M3 共 3 项纯 AssertionError（M2 在旧生产代码上重新精确失败于字符串跨度被截断而非期望完整文本块跨度）、M4 正对照通过、0 error，verifiedRed=true；正式锁定 v2 测试文件 SHA-256 = d878e0b5c49f114145fcd87f634a1e07fcac2b4ce71af8fdcc4282ac2eec48f7，随后在未再改动的 v2 锁定测试上完成 GREEN。

<!-- CONT-DEBUG-DOCS:C32 -->

---

## 33. 追加第三十三轮 C33 更新（本节为最新分支代码提交与测试结果）

- **C33 修复提交（分支代码 tip）**：`df3eee12a4c5ca74b68bd9e1b4cc1ad14188b70c`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/df3eee12a4c5ca74b68bd9e1b4cc1ad14188b70c ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实诊断报告脱敏泄漏缺陷（C33：URL userinfo 账号密码完全未脱敏、`/storage` 与 `/Users` 含空格路径在首个空格截断致文件名后半/用户名后半与私有目录明文残留）**：
  - 影响面：设置页导出脱敏诊断报告（`formatDiagnosticReport` → `sanitizeDiagnosticText`）及错误详情脱敏。报告文案明确承诺「已脱敏……排除 API Key……与私人文件完整路径」，以下三种情况却会把明文凭据或私有文件名后半截留给外部分享者。
  - 根因①（URL userinfo 凭据零规则）：原代码只有 URL query 脱敏且保留问号前子串，对 `https://user:password@host/path?query` 只去 query，保留 `user:password`；无 `?` 的 `http://user:password@host` 更原样保留（RED M1 实测 `Sup3rSecretPass` 与 `AnotherPass99` 均未脱敏）。代理地址/带凭据 endpoint 进入异常文本时直接泄露密码。
  - 根因②（`/storage` 等存储路径正则遇空格截断）：`/(?:storage|data|sdcard|mnt)/[^\\s"'<>]+` 以空白结尾，文件名含空格时只替换前半段，空格后的私有文件名后半截原样留在 `<path-redacted>` 后（RED M2 实测残留「秘密笔记.txt」）。
  - 根因③（`/Users`、`/home` 用户名段不含空格）：`[^/\\s"'<>]+` 只匹配到空格前，后续可选段要求紧跟 `/` 匹配不到 → 含空格用户名（如 `jing yi`）的后半段与整段私有子路径全部残留（RED M3 实测残留 `yi/私有 目录/密码 清单.txt`）。
  - 修复（只改 `sanitizeDiagnosticText` 三条正则规则）：①在 query 脱敏前先加 userinfo 规则（`scheme://` 后不含 `/`、空白、`@`、引号的非空段以 `@` 结尾 → 替换为 `<scheme>://<userinfo-redacted>@`），随后原有 query 规则继续替换 `?` 后参数，保留主机名便于诊断且不误伤普通无 userinfo URL；②存储路径正则字符集允许空格但停在换行与引号/尖括号/分号/逗号/右括号等分隔符，取 `m.value.trimEnd()` 前三段生成原有 `/storage/emulated/<path-redacted>`；③用户目录正则同样允许空格并停在分隔符，仍取 `split('/')` 下标 1 输出 `/Users/<path-redacted>` 或 `/home/<path-redacted>`。Windows 盘符规则特意不放宽空格以严守 R8Low 锁定测试「同一行多 token 不吞后续 https URL」契约。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、首轮正式 RED 一次干净通过）**：
  - 新 JVM 测试 `DiagnosticSanitizerBoundaryRedTest` 4 项：M1（带 userinfo 的 http/https URL 含 query 与不含 query 两种形态密码和用户名均消失、主机保留）、M2（安卓 Download 含空格文件名整体脱敏无残留）、M3（含空格用户名与私有子路径整体脱敏）在旧代码上失败为纯 `java.lang.AssertionError`；M4（标准引号 apiKey、普通无参 https URL 原样保留、无空格存储路径、Windows 盘符路径）正对照通过。共运行 **4 项、失败 3 项（精确 M1–M3）、通过 1 项正对照**、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `ec98fa42cf3d614438f1754ae827e54470098071329bed8c02c72d40d3be400c`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与 `AgW1DocAndSanitizerRedJvmTest`、`AgW1SecurityGreenSeamJvmTest`、`R8LowSanitizerPostSeamJvmTest`、`V832GuidesAndStopJvmTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **497 项（0 失败、0 错误、2 跳过，106 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`V832DiagnosticApprovalAndSettingsUiInstrumentedTest` 2/2、`PermissionAndCompactInstrumentedTest` 4/4、`DocumentEngineInstrumentedTest` 3/3，共 **9/9** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮 precheck、正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C33 -->

---

## 34. 追加第三十四轮 C34 更新（本节为最新分支代码提交与测试结果）

- **C34 修复提交（分支代码 tip）**：`84915f4290c2dac8604412dc1ab01e1fb8693e37`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/84915f4290c2dac8604412dc1ab01e1fb8693e37 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的真实 SSE 行长度防 OOM 门禁误判缺陷（C34：`readUtf8LineLimited` 用 Okio 整个缓冲区大小 `buffer.size` 判单行超限，把预缓冲的多条短行总长与换行终止符字节也计入当前行长度）**：
  - 影响面：`HttpBodyLimits.readUtf8LineLimited` 是 `DeepSeekApi` 与 `AnthropicApi` 流式 SSE 循环逐行读取的唯一入口（默认上限 `MAX_SSE_LINE_BYTES = 8 MiB`）。Okio `request(size + 1)` 按网络 segment（通常 8 KB）预读，缓冲区里常会同时积有多条 SSE 行；当上游发送快、应用协程短暂调度滞后或显式传入较小 `maxLineBytes` 时，多条短行总字节超过上限就会被误判为「单行超限」抛出 IOException 中止整次模型流式回复。
  - 根因①（预缓冲多条短行被当单行超长误杀）：循环在查找换行符 `nl` 之前先判 `source.buffer.size > maxLineBytes`，而 `buffer.size` 包含第一条换行之后的后续行字节——即使第一行本身只有十几个字节也直接抛异常（RED M1 实测 10 条各 12 字节的行在 `maxLineBytes=64` 下第 1 行即抛 IOException）。
  - 根因②（把 `\n`/`\r\n` 换行字节计入行长）：单行正文长度恰好等于 `maxLineBytes` 时，`buffer.size` 为 `maxLineBytes + 1`（LF）或 `+ 2`（CRLF）均超过上限而被误拒（RED M2 实测 32 字节正文 + LF/CRLF 均被误抛 IOException）。
  - 修复（只改 `HttpBodyLimits.kt` 中 `readUtf8LineLimited` 循环内判长与读取块，常量、`readPreviewLimited`、`readNonStreamStrict` 与异常文案零改动）：先算 `nl = source.buffer.indexOf(newlineByte, scanFrom)`；`nl >= 0` 时按当前行正文范围求 `lineEnd`（前字节为 CR 则 `nl - 1` 否则 `nl`），仅判 `lineEnd > maxLineBytes` 并 `readUtf8(lineEnd)` + 精确 `skip(nl - lineEnd + 1L)`；仅当 `nl < 0`（缓冲区内全部为当前未完结行）时才用 `size > maxLineBytes` 判超限，原 `reachedEof`/`request(size + 1L)` 增量扫描与 EOF 分支不变——真超限行照常拒绝，预缓冲短行与恰好达上限行不再误杀。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、按实证根因用 3 测试结构：2 目标失败 + 1 正对照，不凑第 3 个假红）**：
  - 新 JVM 测试 `HttpLineLengthBoundaryRedTest` 3 项：M1（10 条远低于上限的短行全部预缓冲在 `okio.Buffer` 中，逐行读取应完整返回且不抛异常，测试内用 `runCatching` 把旧代码抛出的 IOException 转成纯断言失败以杜绝 JUnit error 混入）、M2（32 字节正文 + LF 与 + CRLF 在 `cap=32` 下应原样返回正文）在旧代码上分别失败为纯 `java.lang.AssertionError` 与 `org.junit.ComparisonFailure`；M3（无换行超限行与带换行但首行超上限仍抛含「上限」的 IOException，常规 CRLF/空行/EOF 切分不变）正对照通过。共运行 **3 项、失败 2 项（精确 M1/M2）、通过 1 项正对照**、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `40d13df284425887f1328c4cae676a6129947e974ac364ea3767092a2a11083c`，3 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 3/3 与 `HttpBodyMemoryLimitTest`（含 2 万行 Okio 原生逐行等价/吞吐对照、MockWebServer 7 字节分片 CRLF 重组与超大行快速中止）、`ProviderProfileAndKeyTest`、`DeepSeekApiTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **500 项（0 失败、0 错误、2 跳过，107 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`AgentClosedLoopInstrumentedTest` 5/5、`HarnessAndQueueBugfixInstrumentedTest` 9/9、`StrictAttachmentBudgetInstrumentedTest` 5/5，共 **19/19** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：
  - 正式 RED 前 precheck 首轮在 0 次构建、0 次测试执行（生产代码始终 0 改动）时拦截测试初稿源码含 
 与 
 字面反斜杠（项目测试零反斜杠规则），未产生任何编译或测试产物。处理：仅用 Edit 将测试中的 LF/CRLF 构造改为 lf = 10.toChar() 与 cr = 13.toChar() 字符拼接（拼出的实际换行字节与期望断言字符串完全一致，所有期望值与断言逻辑零改动），随后 precheck 与正式纯测试 RED 一次通过并锁定测试文件 SHA-256（正式 RED 与后续 GREEN 全程该 SHA 字节不变，正式 RED/GREEN 产品测试阶段无失败重跑事故）。

<!-- CONT-DEBUG-DOCS:C34 -->

---

## 35. 追加第三十五轮 C35 更新（本节为最新分支代码提交与测试结果）

- **C35 修复提交（分支代码 tip）**：`327319370ea7efcd7d2a5451d1856313c0205009`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/327319370ea7efcd7d2a5451d1856313c0205009 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的联网抓取工具两处真实边界与安全缺陷（C35：`WebFetchTool` HTML 实体链式二次解码，以及初始 URL 漏拒内嵌 userinfo 凭据导致明文密码写入输出）**：
  - 根因①（HTML 实体链式二次解码）：`stripHtml` 依次链式替换 `&nbsp;`、`&amp;`、`&lt;`、`&gt;`、`&quot;`、`&#39;` 与数字实体正则。由于 `&amp;` 在最前被替换成 `&`，原本表示字面实体源码的 `&amp;lt;div&amp;gt;` 先变 `&lt;div&gt;` 再被二次展开成 `<div>`，`&amp;#60;` 变 `<`，`&amp;quot;` 变引号；而 `&amp;nbsp;` 却因 `&nbsp;` 替换已先执行完而残留为 `&nbsp;`，同一函数内部行为自相矛盾。网页中用于展示代码片段的转义标记被还原成裸标签字符，既破坏文本内容，也给模型阅读带来标记混淆（RED M1 实测输出 `escaped: <div> &amp; " ' < &nbsp;`）。
  - 根因②（初始 URL 未拒内嵌凭据且明文密码入上下文）：类 KDoc 明确承诺拒绝 `embedded credentials`，重定向目标检查 `allowedRedirectTarget` 也检查了 `target.username`/`target.password` 非空即拒绝，但入口 `parseUrl` 漏了对初始 URL 的同样检查。`https://alice:密码@host/path` 会被正常接受并送入 OkHttp 发起请求（userinfo 会被 OkHttp 转成 Basic 认证头），且 `execute` 输出里的 `URL: $currentUrl` 通过 `HttpUrl.toString()` 把 `alice:密码` 明文写进工具返回文本、会话记录和后续模型上下文（RED M2 实测带密码与仅用户名两种 userinfo URL 都成功返回 200 并进入请求执行层）。
  - 修复（只改 `WebFetchTool.kt` 中 `parseUrl` 校验、HTML 实体单次解码替换块与新增私有正则常量；`readLimitedText` 签名与截断逻辑、`allowedRedirectTarget`、SSRF 地址拦截、字节与字符上限、超时与 UA 全部零改动）：①`parseUrl` 在 scheme 校验后拒绝 `url.username` 或 `url.password` 非空的 URL（抛 `IllegalArgumentException`，文案不回显 URL 或密码），在发起任何网络连接前拦截；②`stripHtml` 改为单个 `HTML_ENTITY_REGEX` 一次从左到右非重叠替换，替换结果不再被二次扫描，每个源实体引用最多解码一次，`&amp;lt;` 稳定保留字面 `&lt;`，普通 `&amp;`/`&lt;`/数字实体解码结果与原先一致；公共常量 `NUMERIC_ENTITY_REGEX` 保留未删。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、按实证根因用 3 测试结构：2 目标失败 + 1 正对照，不凑第 3 个假红；全程内存 OkHttp application interceptor 直接返回 Response，零 socket、零 DNS、零外网）**：
  - 新 JVM 测试 `WebFetchBoundaryRedTest` 3 项：M1（`&amp;lt;div&amp;gt;` 等转义实体应单次解码保留字面实体文本）与 M2（带密码 userinfo URL 与仅用户名 userinfo URL 均应在进入 OkHttp 请求执行层前被拒绝，且输出与异常消息均不得含明文密码）在旧代码上分别以纯 `java.lang.AssertionError` 失败；M3（普通单次命名/数字实体正常解码、script/style 正常剥离、无凭据正常 URL 正常抓取并回显 URL 头）正对照通过。共运行 **3 项、失败 2 项（精确 M1/M2）、通过 1 项正对照**、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `1e7d343fad5dfab79773b29b3ae35c44c681eb4691f56d420ff06bea09645ea4`，3 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 3/3 与 `WorkspaceTest`（含既有 webFetch 同源重定向跟随、跨主机拒绝、端口变更拒绝、回环地址拦截）、`AgW2BudgetAndWebFetchRedJvmTest`（含截断 UTF-8 边界、数字实体解码、UA 版本号）、`AgW2ProtocolSeamJvmTest`、`ProviderProfileAndKeyTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **503 项（0 失败、0 错误、2 跳过，108 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`AgentClosedLoopInstrumentedTest` 5/5、`HarnessAndQueueBugfixInstrumentedTest` 9/9、`StrictAttachmentBudgetInstrumentedTest` 5/5，共 **19/19** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：
  - C35 测试夹具 v1→v2 修正披露（未改动任何断言语义、未改生产代码、非放宽断言）：RED v1 在纯测试基线（生产代码 git diff 为空）跑出 3 项失败 0 error（testSha256=e729a9352d61886fa7e73494da286378fd2d279df19c4925b04032d2f6ec3371），但失败原因是离线 OkHttp 夹具 offlineClient 只用 toResponseBody(contentType) 设置了响应体 MediaType，漏在 Response.Builder 上设置 HTTP Content-Type 响应头；而 WebFetchTool.execute 读取的是 response.header("Content-Type") 来判定是否走 stripHtml，导致夹具返回的 HTML 正文未被剥离标签与实体解码（输出 Content-Type: unknown 与原始 HTML），正对照 M3 也因此误失败，M1 失败原因不纯粹对应目标实体二次解码缺陷。随后按 v1→v2 规程备份 v1 测试源码（test-v1-missing-content-type-header.kt，SHA e729a935…）、verified-red-v1.json、RED v1 日志与测试 XML 后，确认生产代码仍为 HEAD 原样（git diff --quiet 通过），只在测试助手函数 offlineClient 的 Response.Builder 链上插入一行 .header("Content-Type", contentType)（M1/M2/M3 三个测试方法块及全部断言行逐字未动，三个方法块 SHA-256 与 v1 完全相同，已脚本断言核验），随后重新跑 precheck（0 构建通过）与官方 RED v2（生产代码依旧零修改），得到干净 RED：3 项运行、M1 与 M2 两个目标方法均因真实产品 Bug 以 java.lang.AssertionError 失败（M1 输出 escaped: <div> &amp; " ' < &nbsp;，确为实体二次解码；M2 userinfo URL 被接受并成功进入 OkHttp 层）、M3 正对照通过、0 error，v2 锁定 testSha256=1e7d343fad5dfab79773b29b3ae35c44c681eb4691f56d420ff06bea09645ea4。
  - C35 环境恢复披露（非代码失败，未改测试未放宽断言）：首次 green-push 在定向 GREEN（53.2s 全过）与分支全量 JVM（503 项，0 失败 0 错误，2 跳过，108 套件）+ lintDebug + 隔离 APK 构建全部通过后，执行 adb install -r 隔离包 APK 时因宿主机 ADB/模拟器栈卡死（adb install 240 秒超时抛 TimeoutExpired，随后 adb shell 也挂起，重启 ADB server 后 emulator-5554 仍报 offline）而中止退出（备份 green-push-driver-attempt1-adb-timeout.log、green-full-jvm-lint-build-attempt1-pass.log 与 emulator-coldstart.log）。恢复过程只终止了卡死的测试 AVD qemu 进程（PID 6828，命令行确认为 -avd Pixel_7_API_36），按本机稳定参数（4 核、2048M、swiftshader_indirect、-no-snapshot-save -no-snapshot-load）冷启动该测试虚拟机，52.5 秒 boot_completed=1、loadavg 3.63、package service found，未触碰任何用户进程或正式包 com.example.dalyoko。随后在未回退已应用补丁的情况下完整重跑 green-push（补丁状态 already-applied，定向 JVM、全量 JVM/Lint/隔离构建、APK 安装与设备测试、提交与推送全部重新执行，锁定测试文件 SHA 与方法块 SHA 全程字节不变）。

<!-- CONT-DEBUG-DOCS:C35 -->

---

## 36. 追加第三十六轮 C36 更新（本节为最新分支代码提交与测试结果）

- **C36 修复提交（分支代码 tip）**：`056d9e7d28649b40d2e9c1394cb0766d6e1d41cf`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/056d9e7d28649b40d2e9c1394cb0766d6e1d41cf ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的「保存当前版本副本」路径切分错误（C36：`saveCurrentVersionAsCopy` 对含父目录的全路径做 `lastIndexOf('.')`，把含点目录名或子目录点文件的副本写到错误位置/错误名字）**：
  - 影响面：文件快照回滚/版本保护界面中「保存当前版本副本」调用的 `FileRollbackManager.saveCurrentVersionAsCopy(runId, relativePath)`，作用是在不覆盖原文件的前提下把当前文件备份到同目录。
  - 根因①（父目录含点、文件名无扩展名）：旧代码直接 `val dot = canonical.lastIndexOf('.')`（`canonical` 为含全部父目录的工作区相对路径），未判断点号是否位于最后一个路径分隔符之后。对 `v1.2/README` 或 `src.v2/lib/pkg/notes`，点号落在目录名 `v1.2` 内（索引 2 > 0），`base` 被切成 `v1`、`ext` 变成 `.2/README`，副本候选路径变成 `v1.current-copy.2/README`；随后 `writeBytes` 内的 `ensureDirectory(...).mkdirs()` 会在工作区新建本不该存在的兄弟目录 `v1.current-copy.2/`，把副本写进错误的新目录（原目录里找不到副本，工作区多出垃圾目录）。RED M1 实测返回 `v1.current-copy.2/README` 而非期望的 `v1.2/README.current-copy`。
  - 根因②（子目录点文件丢失原名）：点文件 `.env` 的首字符就是点；放在根目录时索引为 0 走 `dot > 0` false 得到 `.env.current-copy`，但放在子目录 `dir/.env` 时点号索引为 4 > 0 被误判为扩展名分隔，`base` 只剩 `dir/`、`ext` 为整个 `.env`，副本名变成 `dir/.current-copy.env`，原文件名 `.env` 完全丢失（RED M2 实测 `dir/.env` 与 `dir/.gitignore` 均生成 `.current-copy.<name>`）。
  - 修复（只改 `saveCurrentVersionAsCopy` 中 `base`/`ext` 切分的 4 行为 6 行，不改其他函数与常量）：先算文件名起点 `val nameStart = canonical.lastIndexOf('/') + 1`，引入 `val hasExt = dot > nameStart`（点号确实在文件名内部且不是文件名第一个字符才视为扩展名分隔）。修复后 `v1.2/README` → `v1.2/README.current-copy`、`dir/.env` → `dir/.env.current-copy`；普通 `agent-new.txt` → `agent-new.current-copy.txt`、冲突 `-2` 递增、`archive.tar.gz` → `archive.tar.current-copy.gz` 的既有 `lastIndexOf` 扩展名行为逐字保留；`rollbackCopyCandidate` 及其 `a.tar.gz → a.rollback-copy.tar.gz` 既有锁定测试契约完全未触碰。
- **正式 TDD（纯测试仪器 RED，RED 前生产代码 `git diff --quiet` 0 改动、按实证根因用 3 测试结构：2 目标失败 + 1 正对照，不凑第 3 个假红）**：
  - 新仪器测试 `RollbackCurrentCopyNameRedInstrumentedTest` 3 项（内存 Room `AppDatabase` + 独立缓存工作区 + 真实 `SnapshottingTool` 日志写入，隔离包 `.validation` 内运行）：M1（`v1.2/README` 与多层 `src.v2/lib/pkg/notes` 副本应在原目录内且不产生 `v1.current-copy.2`/`src.current-copy.v2` 新目录）与 M2（`dir/.env`、`dir/.gitignore` 副本应保留完整点文件名）在旧代码上均以纯 `org.junit.ComparisonFailure` 失败；M3（根目录无点文件 `plain`、根目录点文件 `.env`、普通 `notes/a.txt` 与第二次冲突 `-2` 后缀、`archive.tar.gz` 多扩展名既有行为）正对照通过。共运行 **3 项、失败 2 项（精确 M1/M2）、通过 1 项正对照**、0 崩溃 0 超时，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `aeec5c1e9b300be3344508e9dfe4bfbadd853f0453b778e70666959b2618e48e`，3 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：锁定新类 **3/3 × 3 个独立进程**（每次前 `pm clear` 断言 `Success`）全部通过，测试 SHA 不变。既有设备回归（含 `V83RollbackContextAuditInstrumentedTest` 的 `bug40` 当前版本副本用例、`FileRollbackInstrumentedTest`、`V84RollbackAndLeafInstrumentedTest`、`V87FileRollbackOrderRedTest`）：`com.example.dalyoko.harness.V83RollbackContextAuditInstrumentedTest` 14/14、`com.example.dalyoko.harness.FileRollbackInstrumentedTest` 2/2、`com.example.dalyoko.harness.V84RollbackAndLeafInstrumentedTest` 5/5、`com.example.dalyoko.harness.V87FileRollbackOrderRedTest` 2/2，共 **23/23** 项全部通过。分支全量 JVM **503 项（0 失败、0 错误、2 跳过，108 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮 precheck、正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C36 -->

---

## 37. 追加第三十七轮 C37 更新（本节为最新分支代码提交与测试结果）

- **C37 修复提交（分支代码 tip）**：`7fb86bd8264bf0d261ab58c4f40695ac72a84342`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/7fb86bd8264bf0d261ab58c4f40695ac72a84342 ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **修复的分段摘要构建对工具调用体长度失明与长正文滑窗丢工具参数缺陷（C37：`ContextSegments.buildSegments` 切窗与分组预算仍只看 `m.content`，以及未同步升级缓存策略版本）**：
  - 根因①（纯工具调用大参数不切窗、不计分组预算）：C18 已把短组 `transcript`/`keywords` 改为 `bodyOf`（含 `toolText`），但 `for (m in meaningful)` 循环的分支条件 `m.content.length <= windowSize` 与 `pendingChars` 累加的 `m.content.length` 仍是纯正文长度。Agent 写大文件时纯工具调用消息 `content` 为空而 `toolCallsJson` 常达数千至上万字：单条 9,000+ 字参数消息直接进短组输出一个约 9,700 字的单段（RED M1 实测段数=1，`maxPerMessageChars=2,000` 失效）；连续 12 条这样的工具调用配短工具结果，`pendingChars` 每条只加 0 和工具结果的几个字，永不触发 `maxSegmentChars` 冲刷，聚成实测 **9,757 字**的巨型段（RED M2），挤爆分段摘要模型单段预算。
  - 根因②（长正文带工具调用滑窗丢参数）：当助手消息 `content.length > windowSize` 时走滑窗分支，但 `winText = m.content.substring(ws, we)` 只切正文，`body = winText`，工具调用名与参数 `toolText` 完全从 `transcript` 和 `keywords` 消失（RED M3 实测各窗口均不含 `files_write` 与参数文件名 `zirconium_sulfate_881`）。
  - 根因③（旧摘要缓存陈旧风险）：`content` 超长且带工具调用的消息，其 `segmentKey` 由消息 id、`contentVersionOf` 与窗口偏移组成，补入 `toolText` 后 `segmentKey` 不变而 `transcript` 变了；若不升 `CURRENT_SUMMARY_POLICY_VERSION`，`segmentSummaryCacheKey` 会命中 Room `segment_summary` 里修复前不含工具调用的旧摘要。
  - 修复（只改 `ContextSegments.kt`，公开签名、`slidingWindows`、`extractKeywords`、`emitGroup`、`selectSegmentsForSummary` 零改动）：抽内部局部 `toolTextOf(m)` 供 `bodyOf` 与滑窗共用（`bodyOf` 返回值对所有输入逐字不变）；短组条件与 `len` 改用 `mBody = bodyOf(m)`（无工具消息 `mBody == m.content`，分组与 `segmentKey` 逐字节不变）；`m.content.length > windowSize` 分支仍按 `m.content` 的 `[ws, we)` 切窗以保持 `V83` `sourceSpans` 契约，并在 `winText` 后拼接 `toolText` 生成 `body` 与 `keywords`（`toolText` 为空时输出与旧代码逐字一致）；新增 `mBody.length > windowSize`（正文未超长但工具体超长）滑窗分支对 `mBody` 滑窗（`keyNode` 带 `@body:` 前缀）；`CURRENT_SUMMARY_POLICY_VERSION` 从 3 升至 4 隔离旧缓存行（不改 Room schema、零迁移）。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动）**：
  - 新 JVM 测试 `ContextSegmentsWindowToolBodyRedTest` 4 项：M1（9,000+ 字纯工具参数必须切成 ≥4 个 ≤2,100 字 transcript 的滑窗，首个滑窗含 `files_write` 与路径前缀、末个滑窗含参数末尾内容不截断）、M2（12 条工具调用消息分组最大 `transcript` ≤ 5,000 字且不丢消息 id）、M3（6,000 字正文带工具调用时各窗 transcript 含工具名/参数、`sourceSpans` 仍指向原 `m.content` 区间且原文在 `transcript` 中、关键词都在 `transcript` 中、策略版本 >3）在旧代码上全部失败为纯 `java.lang.AssertionError`；M4（短纯文本段精确格式/稳定 `segmentKey`、纯长正文滑窗 `sourceSpans` 全覆盖无空洞）正对照通过。共运行 **4 项、失败 3 项（精确 M1–M3）、通过 1 项正对照**、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `1e5672625f17ea9965ba9f9be1e10c009ebebc339fa2dd6e36d9635f3ee39c4f`，4 个测试方法块 SHA-256 在 RED 与 GREEN 提交间逐字节一致。
- **GREEN 与回归实测**：新测试 4/4 与 `ContextSegmentsToolCallSummaryRedTest`（C18 锁定）、`V83ContextIntegrityJvmTest`（V83 滑窗/`sourceSpans` 覆盖与关键词锁定）、`EditableContextEngineTest`、`ContextCompactorToolCallCoverageRedTest`、`V84PureLogicJvmTest` 定向 JVM 全过（测试文件 SHA 与方法块 SHA 不变）；分支全量 JVM **507 项（0 失败、0 错误、2 跳过，109 套件，全量前清空旧 XML）**、`lintDebug` 0 Error、隔离构建全部通过。隔离包 `.validation` 设备回归（含验证 `CURRENT_SUMMARY_POLICY_VERSION` 策略版本复用守卫的 `V84PrewarmCoverageInstrumentedTest`，每类前 `pm clear` 断言 `Success`）：`V84PrewarmCoverageInstrumentedTest` 3/3、`AgentClosedLoopInstrumentedTest` 5/5、`HarnessAndQueueBugfixInstrumentedTest` 9/9、`StrictAttachmentBudgetInstrumentedTest` 5/5，共 **22/22** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：
  - C37 M1 断言量词修正 v1→v2 披露（全程留痕、生产代码未迎合错误测试修改、未删除长度/切窗主断言）：正式 RED v1 本身是干净的（4 项运行、M1/M2/M3 三个目标方法纯 AssertionError 失败、M4 正对照通过、0 error、生产代码 0 改动，v1 testSha256=3962cd6c3bbbc41f37ab873407aeca0289a560ffa248eaca5ba468281acacd37）。首次进入 green-push 应用生产补丁后，5 个既有回归测试类（C18 ContextSegmentsToolCallSummaryRedTest、V83ContextIntegrityJvmTest、EditableContextEngineTest、ContextCompactorToolCallCoverageRedTest、V84PureLogicJvmTest）全部通过，新测试 M2/M3/M4 也通过，唯独 M1 在其最后一行 assertTrue("工具名必须出现在滑窗正文里", segs.all { it.transcript.contains("files_write") }) 失败（M1 的 segs.size>=4 切窗数断言、transcript<=2,100 长度上限断言、messageIds 断言、关键词包含断言均已在修复后通过）。根因是测试作者量词笔误："[工具调用] files_write 参数：" 与路径位于拼接文本 mBody 的最开头（偏移 0 附近），2,000 字宽的重叠滑窗只有首个窗口覆盖偏移 0，后续窗口自然落在中间 content 字符区而不含该前缀——这与既有 V83ContextIntegrityJvmTest 对 10,000 字长文滑窗的开头标记断言用 segs.any / 单处包含、而不用 segs.all 的语义一致，滑动窗口文本切片本来就不可能让每个窗口都含开头前缀。处理严格按 v1→v2 规程：完整备份 v1 测试文件（test-v1-all-windows-contain-prefix.kt，SHA 已核验等于记录值）、verified-red-v1.json、RED v1 Gradle 日志、首次失败定向 GREEN 日志/驱动日志与失败 XML 到 logs/cont-debug-c37/；用 git checkout HEAD 将 ContextSegments.kt 生产补丁完整撤回干净 HEAD（git diff --quiet 通过、porcelain 仅余未跟踪测试文件），仅在 M1 内把该行 1 行替换为 2 行：①assertTrue 首个滑窗必须保留工具名与路径前缀（segs.first() 同时含 files_write 与 src/big_module.kt——前缀与文件名非被截断丢失）②新增 assertTrue 末个滑窗必须覆盖工具参数末尾（segs.last() 含 bigContent.takeLast(30)——证明参数尾部未被截断，反而比 v1 多一条覆盖断言）。脚本 diff 核对全文件仅此 1 行变 2 行，M2/M3/M4 方法块 SHA-256 与 v1 完全相同、M1 方法块 SHA 因该处断言变更而不同；随后在未改动的干净生产基线上重跑 precheck（0 构建通过）与官方纯测试 RED v2（4 项运行、M1/M2/M3 精确 3 个纯 AssertionError 失败、M4 正对照通过、0 error，verifiedRed=true），正式锁定 v2 测试文件 SHA 后重新完整执行 green-push 全流程。

<!-- CONT-DEBUG-DOCS:C37 -->

---

## 38. 追加第三十八轮 C38 更新（本节为最新分支代码提交与测试结果）

- **C38 修复提交（分支代码 tip）**：`d82b216ff7103738b569ab86ef49b0b64c07739c`（GitHub：https://github.com/Elhsin-Karte/DALYOKO/commit/d82b216ff7103738b569ab86ef49b0b64c07739c ），分支报告在其后有一个纯文档追加提交，不改 `app/` 树。评阅 `main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 未变。
- **执行与集成方式披露**：本轮按用户指令「派遣个子智能体继续干 C38」由独立子智能体在隔离 worktree（`D:\Android\DALYOKO-c38`，独立分支 `debug/c38-subagent`、独立 `GRADLE_USER_HOME`，纯 JVM 测试、不碰模拟器、不推远端）完成纯测试 RED→GREEN→全量 JVM/Lint 验证并在本地提交代码 commit；主线随后以纯快进（`--ff-only`）方式将该代码 commit 合入 `debug/continuous-audit`，在主线独立重跑验证与设备回归后，仅用 REST `force=false` 快进推送 `debug/continuous-audit`（`main` 与 `feature/skill-marketplace` 均未动）。
- **修复的 Markdown 块级 CommonMark 解析两处真实语义错误（C38：`MarkdownParser` ATX 标题可选尾缀闭合 `#` 序列未剥离，以及有序列表标记误用 Unicode `Char.isDigit()` 且无 1–9 位上限）**：
  - 根因①（ATX 标题尾缀闭合 `#` 未剥离）：CommonMark 4.2 规定行尾可选的闭合序列——即前置空白（空格/Tab）、后跟全为空白的连续 `#` 串——不属于标题内容。旧 `parseHeading` 只做 `line.substring(contentStart).trim()`，把 `## foo ##` 解析成文本为 `foo ##` 的标题，预览里多出字面 `##`。修复按 CommonMark 规则剥离尾缀闭合序列（仅当 `#` 串前有空格/Tab 且其后只有空白；`### ###` 这类纯闭合序列得到空标题；而 `# foo#` 的 `#` 紧贴文字、`### foo ### b` 闭合串后有非空白正文、行内代码或 `#5` 均不误剥，M3 正对照逐项锁定）。
  - 根因②（有序列表序号字符集与位数不受约束）：旧 `parseListItem` 用 `line[numberEnd].isDigit()` 收数字且不限位数——Kotlin `isDigit()` 会把全角数字 `１２`、阿拉伯-印度数字 `١` 等 Unicode 非 ASCII 数字当成序号（CommonMark 仅允许 ASCII `0-9`），且 CommonMark 规定序号数字为 1–9 位（10 位及以上如 `1234567890. ten digits` 应为普通段落，旧代码也吞成有序列表，App `MarkdownList` 不保留起始序号字段导致大数字直接变成 1、2 列表）。修复将数字扫描限制为 `'0'..'9'` 且位数 `1..9`（位数超 9 或首字符非 ASCII 数字则不视为有序列表标记，继续走后续段落解析；9 位以内、`0.`、`42)` 正对照 M3 全部保持原行为）。
  - 兼容性：`parseMarkdown` 公开签名、围栏状态机、数学块/表格/引用/分隔线优先级、行内解析均未改动；`MarkdownList` 数据类字段未变（Room/schema/Gradle 零改动）。
- **正式 TDD（纯测试 JVM RED，RED 前生产代码 `git diff --quiet` 0 改动、2 目标失败 + 1 正对照不凑假红）**：
  - 新 JVM 测试 `MarkdownBlockCommonMarkRedTest` 3 项：M1（7 组 ATX 尾缀闭合 `#` 正例：空格/Tab 后缀、`## 标题 ##`、尾串比头串长、`### ###` 空标题）与 M2（全角数字/阿拉伯-印度数字序号拒绝、10 位与 13 位序号拒绝）在旧代码上全部失败为纯断言异常；M3（普通标题、空标题、`### foo ### b` 与 `# foo#` 不剥、`#5` 段落、7 个 `#` 非标题、9 位序号与 `0.`/`42)` 合法列表、无序列表）正对照通过。正式 RED 共 **3 项运行、2 个目标方法失败（精确 M1/M2）、1 个正对照通过**、0 error，`assertionOnly = true`。
  - 锁定测试文件 SHA-256 = `ac77731655ed40a2fa0c97f93d2f0a6e0dcbcda627767018c280606658b81657`，3 个测试方法块 SHA-256 在 RED 与 GREEN 间逐字节一致。
- **GREEN 与回归实测**：子智能体在隔离环境定向 11 个相关 JVM 套件 55 项全过、隔离环境全量 JVM **510 项（0 失败、0 错误、2 跳过，110 套件）**、`lintDebug` 0 Error；主线快进合入并独立重跑全量/验证后确认结果一致（明细见本轮 `cont-debug-c38-summary.json` 与日志）。隔离包 `.validation` 设备回归（每类前 `pm clear` 断言 `Success`）：`LatexAlignmentTest` 3/3、`V87Wave2UiPolishInstrumentedTest` 11/11、`DocumentStudioInstrumentedTest` 2/2、`AgentClosedLoopInstrumentedTest` 5/5，共 **21/21** 项全过。Room v11 / Gradle / schemas 对冻结 `main` 零 diff，零新增依赖。
- **诚实披露**：本轮 precheck、正式 RED 与 GREEN 全流程零披露事故（`disclosures = []`）。

<!-- CONT-DEBUG-DOCS:C38 -->

---

> 后续追加：远端 `debug/continuous-audit` 推进到 `f5bb0218078a7c917f420f99776949c9e490006c`（C38 组：`d82b216` CommonMark ATX 闭合 `#` 与有序列表标记规则 + 报告追加 `f5bb021`）后，再次将其合并入本分支，保留远端 `## 38` 原文与 `CONT-DEBUG-DOCS:C38` 标记，本节顺延为 `## 39`。

## 39. 追加外部审计 N131–N147、Timeline 自动滚动与 Prompt 第十一节修复更新

- **分支与提交**：分支 `debug/continuous-audit`（基于 `d7489f7d1d7895e3cdad843d669fcc4d987e6de1`），代码与测试修复提交为 `f80a3e5c3acd02c63babe1ec132fab8ce6b5afa8`（本地提交，未 push、未合并 `main`、未 amend）；本报告在其后以独立纯文档提交追加，不改 `app/` 树与 C1–C10 原文。本地 `main` 保持 `7b196eaad4952e1b2e7c9f083c06c6c95c8b1669`、`origin/main` 保持 `2dca0b71cac7a7c66ff10387cf3d2cacce9cc2fd` 不变。预存未提交修改 `app/src/main/res/xml/file_paths.xml` 全程未编辑、未暂存、未提交，SHA-256 保持 `168ef10db888e38f6827a984bf05dae45495c3882f708de9f9f991d82b9a43b8`。
- **保护项核对**：相对 `origin/main`（及本轮基线 `d7489f7`），Room 实体、`AppDatabase.kt`、各 `Daos`、`app/schemas`、`app/build.gradle.kts` 零 diff，零新增 Gradle 依赖；`AndroidManifest.xml` 未新增任何权限；品牌 `DALЁKO`、包名、密钥键名、签名回退均未改。既有 JVM 与 androidTest 测试文件相对 HEAD 零 diff、零删除、零 `@Ignore`、零降低断言（含 `AgentEngineTest.failedResultPersistenceDoesNotReportToolFailureAndAskModelToRetry`、`TimelineScrollTest.kt`、`AgentToolBudgetAbortRedTest`、`DocumentStudioInstrumentedTest.kt` 及 `V8Boss`/`V81`/`V82`/`AgW3` 既有断言）；全部新测试仅放在新建文件中。未开启 `returnDefaultValues`，新增 JVM 测试与被测纯 Kotlin seam 不触碰 Android `Context`/`Toast`/`PdfRenderer`/`LruCache`/`TextFieldValue`/`org.json`/`PdfPageTool`。
- **基线实测（`d7489f7` 干净树）**：JVM **86 套件、418 测试、0 失败、0 错误、0 跳过**（XML 备份 `/tmp/r10-baseline-xml`）；`lintDebug` **0 Error、37 Warning、3 Hint**（`/tmp/r10-baseline-lint/lint-results-debug.xml`）；`assembleDebug` 与 `assembleDebugAndroidTest` 均成功（日志 `/tmp/r10-baseline.log`）。
- **正式 TDD RED（生产代码 0 改动时执行，测试源码编译通过）**：
  - 全量 `:app:testDebugUnitTest` 共运行 **457 测试**（418 既有测试全部通过 + 39 新 JVM 测试），其中 **34 项失败且全部为 `java.lang.AssertionError`（0 error、0 skipped）**，非编译失败、非未捕获异常（XML `/tmp/r10-red-xml`，日志 `/tmp/r10-red.log`）。RED 时即通过的 5 个新测试均为契约/正对照：`FileSearchPaginationAuditJvmTest` 的 `n136_shortLinePagesWithinByteBudgetAndEofInvariantMatrix`、`n137_grepMultiPageReassemblyMatchesExactOriginalMatchOrder`，`TodoCompletionPromptAuditJvmTest` 的 `n146_unfinishedPlanStillGuidesModelToContinueRemainingSteps`，`TimelineAutoScrollAuditJvmTest` 的 `timeline_userNewMessageBackToBottomAndConversationSwitchResumeFollowing`，`MarkdownSingleDollarAuditJvmTest` 的 `n140_escapedDollarsAndStandardInlineMathContractUnchanged`。
  - 各新套件 RED 失败数：`DocumentStudioAuditJvmTest` 12/12 失败；`AgentBudgetPersistenceAuditJvmTest` 6/6 失败；`FileSearchPaginationAuditJvmTest` 9 项中 7 失败（2 项正对照通过）；`MarkdownSingleDollarAuditJvmTest` 5 项中 4 失败（1 项正对照通过）；`TimelineAutoScrollAuditJvmTest` 3 项中 2 失败（1 项正对照通过）；`DocxHyperlinkCleanupJvmTest` 2/2 失败；`TodoCompletionPromptAuditJvmTest` 2 项中 1 失败（1 项正对照通过）。
  - **诚实披露（N138 夹具修正与重锁单独 RED）**：全量正式 RED 首轮中，`n138_integralDecimalExponentNullAndMissingDefaultsRemainAccepted` 因测试夹具只创建了 1 个文件却期望整数 limit=3 返回 3 条而失败（`expected:<3> but was:<1>`），属夹具数据准备不足而非精确复现目标缺陷。仅修正夹具数据准备（创建满 `f1.txt`..`f12.txt` 共 12 个文件），**未改任何断言行或期望值**，重新计算并锁定 SHA-256 后，临时还原 HEAD 版 `FileSearchTools.kt` 对该类单独重跑正式 RED：9 测试中 **7 失败、2 通过、0 error**，7 个失败全部为 `java.lang.AssertionError`，且与全量 RED 的 7 个失败方法集合完全相同（该方法现为真实缺陷失败 `expected:<3> but was:<12>`，即旧代码错误接受 `3.0` 之类非严格整数或数量不符）。单独 RED XML 保存于 `/tmp/r10-red-fs-relock.xml`（单文件 JUnit XML）、日志 `/tmp/r10-red-fs-relock.log`。自该重锁后至最终 GREEN 与提交，7 个新 JVM 测试文件 SHA-256 全程未再变化（`sha256sum -c` 全 OK）。
  - 锁定 SHA-256 清单（清单文件 `/tmp/r10-locked-sha.txt`，清单自身 SHA-256 `8204a977590a25c4f3f00caa04235a34f1597ed9e573446f3a11660f74b2ecc0`）：

| 新 JVM 测试文件 | SHA-256 |
| --- | --- |
| `app/src/test/java/com/example/dalyoko/ui/studio/DocumentStudioAuditJvmTest.kt` | `2046ad559ae8d193371dd60b37df97866865424f78740e90ced8e5a39d3422c4` |
| `app/src/test/java/com/example/dalyoko/harness/FileSearchPaginationAuditJvmTest.kt` | `2822a19f5a83cfc4752fa5816ed34f91df689dee9c78792b20a79b3cdd74760d` |
| `app/src/test/java/com/example/dalyoko/data/document/DocxHyperlinkCleanupJvmTest.kt` | `b38c5965d9eceab5a06295492715819720713a9a64bfb22d0da0f3befb21bfdd` |
| `app/src/test/java/com/example/dalyoko/ui/markdown/MarkdownSingleDollarAuditJvmTest.kt` | `c66ea0e4f3d49e98f2f72aebdbfc3c2d420de8fc971c64c14ce4bb6accfe6de2` |
| `app/src/test/java/com/example/dalyoko/harness/AgentBudgetPersistenceAuditJvmTest.kt` | `6da5f53e9b102d8a632e18a1dd6027416275ed03235dd2bf4e6a73da844558ab` |
| `app/src/test/java/com/example/dalyoko/harness/TodoCompletionPromptAuditJvmTest.kt` | `a4de976a2cb3591f3c58a954acafc8cacbbbee4928b1730e74b74f517383f976` |
| `app/src/test/java/com/example/dalyoko/ui/chat/TimelineAutoScrollAuditJvmTest.kt` | `fd03476e9d3055542520907e19b3511862a500c6b71ea1977b5d78a4a225583f` |

- **修复内容摘要（按编号）**：
  - **N131**：`StudioEditorLogic.normalizeStudioSelection` 将反转/越界选区统一夹紧并排序后再切片替换。
  - **N132**：文本变更经 `reduceStudioTextChange` 比较新旧正文，仅正文变化才置 dirty 并压入 undo；纯选区变化不置脏、不入撤销栈。
  - **N133**：脏文档点「打开」先弹确认；确认后进入 SAF 选择器但保留 dirty 直至真正载入成功；取消或读取/解析失败完整保留原正文、选区、dirty、undo/redo；顺带修复顶部返回图标未实际调用 `onBack` 的问题。
  - **N134 / N142**：`runIo` 捕获调用时 `opRev`/`opGen` 代次，过期 IO 完成不得清除并发编辑或新载入文档的 dirty；分享、插入文本页、失败 IO 一律不清 dirty，只有真实保存成功且代次匹配才清 dirty。
  - **N135 / Prompt 15**：新建 `DocumentStudioViewModel`（模板 DOCX 字节仅驻内存 `templateDocxCache`）与 `StudioSavedState` 元数据快照；`Saver` 先把正文同步刷到工作区 `draft.txt`、模板刷到 `template.docx`，savedState JSON 只存路径/页键/选区/dirty/`loadedInitialPath`/`nonPageDirty` 等小型元数据，绝不存完整 PDF/DOCX 字节或大正文；PDF 恢复先查 `pdf-sources` 文件存在再 IO `inspectPdf` 校验页码范围，全部通过才进 `isPdfMode`，失败回文本草稿/toast；`shouldSkipInitialWorkspaceLoad` 避免重建后 `initialWorkspacePath` 覆盖恢复快照。
  - **N136**：范围读严格 lookahead、去除 4096 假截断省略号，代理对安全的 `nextColumn`/`lineTruncated`/`resumeLine`/`resumeColumn` 游标支持超长行无损跨页续读，预算不足返回明确 `OUTPUT_BUDGET_TOO_SMALL` 而非静默丢字；保持既有 `nextStartLine`/`eof`/`partialCursor`/`fullCursor` 契约兼容 `V8Boss`/`V81`。
  - **N137**：grep 按最终 JSON 序列化后的精确 UTF-8 字节预算分页渲染；预算满时保留 `nextOffset` 指向未返回命中，绝不返回 `matches=[]` 且 `truncated=true` 无错误地吞命中；snippet 省略号窗口不拆 UTF-16 代理对且不改动命中真实 `column`；能放进预算的完整长查询不被误截断。
  - **N138**：`files_glob`/`files_grep`/`files_read_range` 等整数参数改用严格整数解析（拒绝字符串数字、布尔、小数、指数非整数及溢出值；兼容整数形式的小数/指数与 null/缺省回退默认）。
  - **N139**：`DocxCodec` 在复制/清理文档关系时跳过所有 `type.substringAfterLast('/') == "hyperlink"` 关系并按新正文重建所需链接关系，替换单链接或删除全部链接不再残留孤儿 hyperlink rId，同时不触碰 styles、header 等非超链接关系及其 target。
  - **N140**：`MarkdownParser` 单 `$` 未闭合不再计入全局 `missingMathClosers` 导致后续公式被整体禁用；`findSingleDollarClosing` 对首个候选不满足条件（如后跟数字的货币 `$`、`$$` 相邻等）直接判本次未闭合返回 `-1`，避免未闭合价格 `$` 吞掉后续 `$x$` 或 `$$...$$`，并保持大量未闭合 `$` 时线性扫描。
  - **N141**：`classifyStudioImport` 以魔数（PDF `%PDF-`、DOCX zip/OOXML、常见图片头等）+ 严格 UTF-8 解码分类，不再只看扩展名；图片/XLSX/不支持类型明确拒绝并给出原因；PDF 先落缓存唯一文件再 `inspectPdf` 校验，DOCX 走 `DocxCodec.readToMarkdown`，纯文本用严格解码结果。
  - **N143**：`resetPdfPagesState` 在重置页序时区分非页编辑（标题等 `nonPageDirty`）：有非页修改时重置页序仍保留 dirty；仅删页/调页后重置可恢复干净状态（兼容既有 `DocumentStudioInstrumentedTest.studioPdfModeLoadsPagesDeletesAndResets` 断言）。
  - **N144**：`uniqueShareTarget` 每次分享使用 UUID 子目录避免 FileProvider 同路径覆盖；`cleanupExpiredShareExports` 递归清理过期子目录，分享失败清理本次子目录；FileProvider authority 仍为 `${context.packageName}.fileprovider`。
  - **N145**：`AgentMessage.clientMessageId`（默认 null，引擎 `emit` 先生成非空 id 再调 `onMessage` 成功后才 `messages += msg`）；`TaskCoordinator.msgHandler` 首行按 `clientMessageId` 查库幂等去重，避免落库重试产生重复行。副作用工具已执行但结果落库失败时不重跑该副作用工具、不丢失剩余工具配对；`recoverUnanswered` 在 `NonCancellable` 下对每个未配对 id 用固定 `clientMessageId` 有界重试最多 3 次，普通落库异常记录 suppressed 并继续处理其他调用，`CancellationException` 立即原样 rethrow 不吞不循环；外层 catch 顺序 `BudgetExceededException` → `CancellationException` → `Exception` 均补齐配对后原样传播原异常（不被落库 ISE 替换）。
  - **N146**：`TodoPlan` 在清单为空或全部完成时返回不带 `Continue executing...` 的完成提示，未完成时保留原继续执行引导。
  - **N147**：`readUriToCache`/`copyImportStreamToCache` 超限或读取中途失败时删除部分写入的目标临时文件；合并 PDF 失败清理本次新建的 `src-*.pdf` 与临时拷贝，不污染后续恢复。
  - **Timeline 自动滚动 + Prompt 12**：新建纯 Kotlin `TimelineAutoScrollState`（`FOLLOWING` / `READING_HISTORY`）与 `TimelineAutoScrollStateSaver`（`\u001F` 分隔，`restore` 异常回退非空默认实例）；`Timeline` 通过 `rememberUpdatedState` 与 `DragStarted`/`DragEnded`/`BottomVisibility`/`RunningChanged`/`InitialOrConversation`/`MessagesChanged`/`BackToBottomClicked` 派发事件：底部停留时 running 切换、新 assistant ID、工具轮次增长继续跟随；上滑阅读历史后多轮工具/流式增长/limit 窗口增长均不劫持，仅用户新发消息、点击「回到底部」（`scrollToAbsoluteBottom`）或切换会话恢复跟随。新增 Compose 多轮工具回归测试 `TimelineMultiTurnToolScrollInstrumentedTest`（2 项）。
- **最终正式验收（四条命令逐字带既定串行参数 `--no-daemon --no-configuration-cache --max-workers=1` 等串行执行）**：
  - `./gradlew :app:testDebugUnitTest`：退出码 **0**（`FORMAL_TEST_EXIT=0`），**93 套件、457 测试、0 失败、0 错误、0 跳过**（86 既有套件 418 测试全过 + 7 新套件 39 测试全过；7 个锁定文件 SHA-256 与 RED 锁定完全一致；XML `/tmp/r10-green-xml`，日志 `/tmp/r10-formal-test.log`）。
  - `./gradlew :app:lintDebug`：退出码 **0**（`FORMAL_LINT_EXIT=0`），**0 Error、37 Warning、3 Hint**，与基线计数完全一致，逐项 `(id, message)` 差集为空（零新增 Lint 问题；日志 `/tmp/r10-formal-lint.log`）。
  - `./gradlew :app:assembleDebug`：退出码 **0**（`FORMAL_ASSEMBLE_DEBUG_EXIT=0`），生成 `app-debug.apk`（26,994,213 B；日志 `/tmp/r10-formal-assemble-debug.log`）。
  - `./gradlew :app:assembleDebugAndroidTest`：退出码 **0**（`FORMAL_ASSEMBLE_ANDROIDTEST_EXIT=0`），生成 `app-debug-androidTest.apk`（6,462,542 B；日志 `/tmp/r10-formal-assemble-androidtest.log`）。
  - **androidTest 状态统一标注：已编译未执行**（本环境无连接设备、无 `/dev/kvm`，不声称任何仪器测试或 Compose UI 测试已在设备运行通过）。
- **既有设备纯文件断言的 JVM 独立复演（不改动仓库测试、不提交临时脚本）**：在 `/tmp/r10-dev-contract/ContractReplay.kt` 逐字复演 `V8Boss`/`V81`/`V82`/`AgW3` 中对纯文件工具的断言，8 组全部 PASS（输出 `ALL 8 CONTRACT REPLAYS PASSED`）：V8Boss grep 分页零重叠 32 项与 2048 字节上限、V8Boss read_range 512 字节上限逐行精确重组及 20000 字符长行 `nextStartLine==2,eof==false,lines[0].length<2000`、V81 128KiB 首尾关键词、V81 第 801 列 snippet、V81 bug21 EOF/`nextStartLine` 不变量矩阵、V82 500 文件分页 `skippedSum==0` 且文件集合精确、AgW3 ReDoS 1.5 秒上限、N136 含代理对长行 `nextColumn`/`resumeColumn` 无损重组。
- **尚未验证的设备行为（已编译未执行 / 未实机执行）**：外部审计手工场景 S01–S10（含系统「不保留活动」下 DocumentStudio 草稿/PDF/undo 恢复、SAF 打开/导出取消与授权、FileProvider 实际跨应用分享与过期清理、PdfRenderer 真实页面渲染与 PDF 页删除/合并、大文档导入导出）以及 `TimelineMultiTurnToolScrollInstrumentedTest` 和既有 `DocumentStudioInstrumentedTest`、`TimelineScrollTest` 等 Compose/仪器用例均未在真机或模拟器执行。
- **已知剩余风险**：①上述设备专属路径（SAF、FileProvider、PdfRenderer、Activity 重建 Saver 与 `StateRestorationTester`、Compose 手势拖拽/嵌套滚动）仅有 JVM 逻辑层与编译保障，未获真机运行证据；②N145 落库幂等依赖 `clientMessageId` 字段透传及 `messageDao().get` 命中，跨进程极端时序下若首次插入已提交但查询前事务可见性或 DAO 主键映射差异仍需真机 Room 实测确认；③进程被系统直接杀死（非「不保留活动」重建）时，尚未触发 `Saver.save` 的最后一次击键若仍在 200ms 防抖窗口内可能依赖上次已刷盘草稿；④长行续读与 grep 分页的内存/耗时在超大单行（数十 MB）或超大目录下的真机表现未实测（JVM 复演已覆盖 20,000 字符长行与 500 文件目录）。

- **与远端 C11–C37 合并后的复验结果（合并树实测，非沿用单方结果）**：`FileSearchTools.kt` 冲突保留本方 N136–N138 字节预算/游标实现（块外收尾代码依赖 `bestEntry`/`minEntry`），同时完整合入远端 C26 的 `WorkspaceGlob` 反斜杠归一化、`FileGlobTool` 相对 `path` 基准目录匹配与 `globFilter` 反斜杠归一化；本方实现同时满足 C26 `nextOffset == offset + returned` 与超长路径首项截短 snippet 返回的要求，`FileSearchSemanticsRedTest` 4/4 通过。串行执行结果：`:app:testDebugUnitTest` 退出码 0（**116 套件、546 测试、0 失败、0 错误、0 跳过**，含远端 22 个新 JVM 测试类与本方 7 个锁定测试类，7 个锁定文件 SHA-256 经 `sha256sum -c` 复核不变）；`:app:lintDebug` 退出码 0（**0 Error、37 Warning、3 Hint**，与基线一致）；`:app:assembleDebug` 与 `:app:assembleDebugAndroidTest` 均退出码 0（androidTest 仍为已编译未执行）。合并提交保留 `f80a3e5`/`0b31aba` 与远端 `c9fcb50` 双方历史，对远端 `debug/continuous-audit` 为纯 fast-forward。

- **第二次合并（合入远端 `f5bb021` C38 组）后复验**：`MarkdownParser.kt` 自动合并同时保留远端 ATX 闭合/有序列表规则与本方 N140 单 `$` 修复，`MarkdownBlockCommonMarkRedTest` 与本方 `MarkdownSingleDollarAuditJvmTest` 均通过。四条命令串行实测：`:app:testDebugUnitTest` **117 套件、549 测试、0 失败、0 错误、0 跳过**（退出码 0）；`:app:lintDebug` **0 Error、37 Warning、3 Hint**（退出码 0）；`:app:assembleDebug` 与 `:app:assembleDebugAndroidTest` 均退出码 0（androidTest 已编译未执行）；7 个锁定测试 SHA-256 复核不变。合并提交同时含 `0b31aba` 与 `f5bb021` 为父提交，对远端 `debug/continuous-audit` 为纯 fast-forward。

<!-- CONT-DEBUG-DOCS:C39 -->
