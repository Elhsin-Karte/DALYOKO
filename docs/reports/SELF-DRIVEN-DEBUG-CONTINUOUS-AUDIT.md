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
