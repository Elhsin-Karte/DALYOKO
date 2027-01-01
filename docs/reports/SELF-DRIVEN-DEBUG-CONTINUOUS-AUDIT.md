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

## 11. 追加外部审计 N131–N147、Timeline 自动滚动与 Prompt 第十一节修复更新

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

<!-- CONT-DEBUG-DOCS:C11 -->
