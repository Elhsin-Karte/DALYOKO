# 更新记录（CHANGELOG）

## 8.6.2（versionCode 80620）— 第七轮质量审查 N85–N105 与 T61–T82 修复及 README 收敛

- 范围：全修 N85–N105 共 21 项并闭环 T61–T82（按拍板不含 T83–T86 组合扩展测试与审查第 11 节大型平台新功能）；Room 保持 v11 零 schema diff、零新增 Gradle 依赖。
- 波次提交：Wave R9-S `decaf1b00bb46cae089ca542e53c3563c0e10918`（N85–N91、N102、n78b）、Wave R9-Q `fb06f577dd77c5b3aad863d6e5076e6f98097327`（N92–N94）、Wave R9-R `c788993f08755a6ebfe6d816818e0a2ea8a90cdc`（N95–N101、N103）、全量 #1 首轮暴露的测试钩子位置修复 `4bb760cbd8c6a8922292ee750f660ae465772626`（N88 测试钩子移至 `SendSnapshotManager.admitForExecution` 末尾），以及全量 #2 首轮暴露的打断自致叶推进 TDD 修复 Wave R9-I `6dd0ec7d35af31ed7a92ff2c4a5eb8469b7e945a`（最终干净验证代码提交，新增锁定测试 `R9InterruptLeafSelfAdvanceRedTest`）。
- `n78b` 授权负向化（不加 Ignore、不删测试类，其余 9 方法字节一致）：`R7WaveMRedTest.kt` 原始字节 SHA-256 由 `a2089288f9c435ff8c165ba59888d703adc6635ba10ed974a0437d269808f421` 变为 `4a2d29120b093d4122f37cf49291ed33f1ab872d3176061a9aae845d2dd3b9e0`；全量停用夹具替代（`DECLARED_FIXTURE_SUBSTITUTIONS = []`），严格整类与有效覆盖口径一致。
- 干净无缓存构建：JVM `391` 项（失败 0、错误 0、跳过 2，78 套件），Lint `0` Error；隔离全量 `124` 类（`@Test` 声明 `547` 项）：首轮一次通过 `124/124` 类（首轮方法通过 `547/547`），复跑通过 `0` 个首轮未过类，严格整类最终覆盖 `124/124`（首轮与复跑分开如实统计，完整披露见 README 5.3–5.9 与验证报告）。
- 首次干净全量（`c788993f08755a6ebfe6d816818e0a2ea8a90cdc`）曾未达标（首轮 117/123、复跑后严格 118/123）并定位修复，未强行冻结；README 按 N105 精简为七节结构并将历史附录完整迁入本文件下方「README 迁入历史详录」，另新增 `docs/known-issues.md`。




## README 迁入历史详录（原 README `## 附：` 历史修复附录整体迁移至此）

> 迁移说明：按第七轮 N105 可读性要求，README 首页只保留七节课程结构与最终验收摘要；以下历史批次的 TDD 细节从 README 附录整体迁入本文件（仅把重复双分号 `；；` 清理为 `；` 并将二级标题改为带 `迁入详录` 前缀的节标题）。> 段落中出现的代码提交 SHA、冻结 SHA、测试类数/项数与当时的失败说明均为对应历史批次当时的真实记录，不代表当前 `main` HEAD 的实时全量结果；当前最终验收数字以 README 5.3/5.4 与 `docs/reports/RELEASE-8.6.2-verification.md` 头部第 1–2 节为准。

## 迁入详录｜8.6.2 阶段 B 全库遍历修复历史摘要（Wave 1 / Wave 2，已包含在当前代码提交中）

- 以下为更早阶段 B 的内部遍历修复历史记录（对应当时的分阶段测试规模，不替代第五节当前最终代码提交的干净树与全量仪器统计；所列提交均已核验为当前干净验证代码提交的祖先，全部包含在本轮全量复验内）。
  - Wave 1 提交：`6f04601e4d4647e2e54690bb66f95b9cd444cef9`；Wave 2 提交：`685168d2bbf5a392bd11ccda0b4f9a1fd347a48c`；导入路径契约回归修复提交：`5b4627dc79c12608220115dba92e29a5e7f9fe92`。
- **Wave 1 TDD 摘要**：未改生产代码时新设备类 `V87Wave1DeepAuditInstrumentedTest` 10/10 断言失败，JVM 预算溢出与递归列表截断复现 RED；修复后新类 10/10 通过，Wave 1 定向组合 9 类 46/46 项通过、JVM 预算与价格 6 类 26/26 项通过。
- **Wave 2 TDD 摘要**：未改生产代码时 Compose 新测试类 `V87Wave2UiPolishInstrumentedTest` 11/11 失败（含触控高度实测 40.38dp 低于 48dp 断言）；修复后 11/11 通过，定向组合设备测试与 WCAG 对比度 JVM 测试全部通过。
- **导入回归闭环**：早期全量跑曾发现 Wave 1 导入哈希命名改变干净 UUID 会话目录名导致 `DeepSeekExportImporterTest` 7 项失败，提交 `5b4627d` 改为干净 ID 保持原名、仅净化后名称加哈希，导入定向回归 4 类 31/31 项全过。
- **Wave 1 修复清单**：
  - 预算 maxTokens 计算 thinkingBudget+output 上限 Int 溢出与 affordable BigDecimal 溢出（溢出导致误暂停）
  - 文件递归 listFilesRecursive 单目录超过 200 项被内部 list 上限静默截断
  - 主线程删除会话时 Room database.query 非主线程断言被 runCatching 吞掉导致暂存附件永久泄漏
  - 聊天页删除会话后 onCleared/flushDraftToDisk 复活孤儿 persistent_drafts 草稿行与悬空附件引用
  - 备份恢复把所有列混在一个 BLOB 列名集合导致以 b64blob: 开头的正常正文被误当 base64 解码失败
  - 合并恢复冲突另存新消息后 context_pins.sourceMessageId / context_references.targetId / branchLeafId 未跟随重映射
  - 独立副本恢复 trial_branches.resultMessageId 与 conversations.sourceConversationId 未重映射成新消息 ID
  - 备份导出 exportBackup 与 ChatBackupExportService 及 writeAndVerifyToDestination 内层吞掉 CancellationException
  - 目标位置回读校验失败时提示文案声称保留副本但未真实落盘（现真实保留到 cacheDir retained-unverified-backup-*）
  - DeepSeek 导入磁盘预算只增不减（失败重试额度虚耗）、目录/文件哈希碰撞覆盖、复制非原子与片段父节点误裁切
  - 队列 sendSnapshotNow 对 CANCELLED/CONSUMED 快照先停掉健康运行再失败（现先校验状态拒绝，绝不误停）
  - 持久任务 stopTask 在启动窗口（DB 状态尚未变 RUNNING）漏取消已注册 Job 导致停止后仍执行计费任务
  - TaskCoordinator 旧 run 完成回调把紧接启动的新 run 的 running 覆盖为 false（并发实测复现）
  - 白名单偏好恢复 permission_mode 不写 policyMigratedKey 导致权限被吞成 CHAT、缺域值校验、预算快照脏值防御
- **Wave 2 修复与优化清单**：
  - RunLedger 手动核对弹窗与 SendReviewDialog 的 verticalScroll/heightIn 修饰符顺序颠倒导致底部按钮不可达
  - BudgetChoiceDialog 在横屏/大字号下 3 个堆叠按钮与非滚动文本区导致金额输入与档位 chips 被裁切（改为可滚动并横向滚动 chips）
  - 记忆中心与上下文面板原文预览弹窗关闭后 peekRequest 未重置，同一 pin 第二次点击无法打开
  - BranchCompareSheet 左右分支选择在 token 用量更新或配置恢复时被重置
  - 聊天重命名/编辑弹窗输入值在旋转后丢失（rememberSaveable）
  - 任务筛选与持久任务中心筛选条件在旋转后丢失
  - FilesScreen 当前目录与待导出路径在旋转后丢失
  - 文档工坊未保存正文旋转恢复丢失、点“新建”直接丢弃未导出修改无确认（加入确认弹窗与 BackHandler）
  - 预算账本输入框在 Flow 外部发射新值时覆盖用户正在输入的内容（只在初始/保存后同步）
  - 深色模式下硬编码深绿/琥珀色文字对比度不足 WCAG AA（统一 statusSuccessColor/statusWarningColor 深色与浅色均 >=4.5）
  - WorkspaceFileLinks 文本链接触控高度不足 48dp（实测 40.38dp -> >=48dp）
  - 持久任务卡/任务项操作按钮行在窄屏大字号下横向溢出（横向滚动）
  - setPinDisabled 更新后未刷新上下文预览 tick 与部分预览 LaunchedEffect 缺 key 导致预览过期
  - API Key 删除设置 busy=true 无 try/finally 导致异常后按钮永久卡死
  - 文档工坊 PDF 列表 item key 混入 idx 导致重排时页面状态错配与多处 catch(Exception) 吞 CancellationException


---

## 迁入详录｜外部第三轮可靠性审查 N20–N35 与 R1 修复记录（历史已合入提交摘要）

- 第三轮外部静态审查针对提交 `5b4627d` 提出 N20–N35 共 16 项与候选点 R1–R4；本人选定全部 16 项正式问题与 R1 修复，三波均已通过字节一致 REST 推送到 GitHub `main` 并包含在当前代码树中：
  - 第三轮 Wave A（外部第三轮可靠性审查 Wave A：N20、N32、N33、N34、N35、N23、N24、N27、N26）：`850bbbd2e285b15c77d66b77e38a1f06701378e2`；
  - 第三轮 Wave B：`95ec7ddc41bac33acebc42c16462d6a4e7feb650`；第三轮 Wave C：`7c25afa1707d1c954250e94b95c62b88be9381a7`。
- 第三轮 TDD 实测摘要（详细 RED/GREEN 原始日志目录与计数保存在本地验收证据 JSON）：Wave B 新增 RED 类在未改生产代码上 7/7 业务断言失败（`phaseB-wB-red4`），修复后同轮 16 设备类 88 项 + 8 JVM 类 30 项首轮全过；Wave C 新增 RED 类 4/4 业务断言失败（`phaseB-wC-red4`），修复后 18 设备类 97 项 + 3 JVM 类 12 项通过。
- 第三轮第一轮全量（`7c25afa`）曾捕获旧预算恢复夹具（`PRICED` 但价格快照为 null）与 N32 拒绝零结算契约冲突，保留 N32 生产防护仅修夹具默认快照后重跑；该闭环已在后续提交纳入回归。
- 第三轮候选点 R2–R4 未改边界保持原有说明：R2 审批超时暂停为既定安全策略；R3 队列查询已有确定性排序兜底；R4 已有哈希快照与中断不自动重发缓解，新增状态表不符合 Room v11 约束。


---

## 迁入详录｜外部第四轮可靠性审查 N36–N57 全 22 项修复与验证记录（TDD 先红后绿）

- **审查来源与范围**：外部审查者在提交 `d7054ec`（未含紧随其后的纯文档提交）基础上提出 N36–N57 共 22 项。本人明确选定 **全部 22 项 N36–N57 修复**，并选定修完后重新干净全量验收、冻结新 `FINAL_SHA` 与刷新桌面原签名 APK 和 PDF/DOCX/MD。
- **四波修复提交（均已字节一致 REST 推送并核验为干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 的祖先）**：
  - Wave D（N36、N37、N38、N40、N41、N51、N56）：`619b9b1420a65b559664cc3e855e41a71e9dddf0`；
  - Wave E（N42、N43、N44、N45、N49、N50）：`afbf3d4d42cda76e2af2ae92721b642324788e5e`；
  - Wave F（N46、N47、N48、N54、N55）：`44088d573cd3a40ba9fab66676cc09d7ef7ca8f5`；
  - Wave G（N39、N52、N53、N57）：`b00d431c54c4a924b338e0a23e3adb4a9aca9fd7`。
- **Room v11 与零依赖硬约束（脚本自动断言通过）**：相对外部第三轮审查基线 `5b4627d`，全部 `@Entity`/`@Database` 定义文件（`Entities.kt`、`V6Entities.kt`、`V7Entities.kt`、`TrialV9Entities.kt`、`AcceptanceEntities.kt`、`AppDatabase.kt`）与 `app/build.gradle.kts` **零差异**（`DALYOKO_DATABASE_VERSION = 11`、表/列/索引集合与 `identityHash` 均不变）；仓库辅助类调整、`withTransaction` 与 DAO `@Query` 调用不改变 Room schema JSON；零新增第三方 Gradle 依赖；全程只对隔离包 `com.example.dalyoko.validation` 执行测试与 `pm clear`，绝不触碰正式包 `com.example.dalyoko` 与用户手机。
- **Wave D（迁移/备份 IO、缺失透出、格式与映射完备性、引用安全清理）**（提交 `619b9b1420a65b559664cc3e855e41a71e9dddf0`，覆盖 N36、N37、N38、N40、N41、N51、N56）：
  - RED（生产源码未改动，目录 `phaseB-wD-red3`）：新测试 **10/10 项业务断言失败**（0 崩溃）。phaseB-wD-red (compile error: 3 missing harness imports + 2 non-suspend helpers calling suspend APIs) did not run tests.
  - 辅助/钩子测试轨说明：N37 UI 文案统一格式化函数（formatFullMigrationExportStatus/Verify/RestoreStatus）与 N51 引用计数清理决策纯函数（cleanupBatchOnlyIfUnreferenced）在修复前不存在，属编译期不可用 helper/seam 测试轨，在 GREEN 阶段以 V87WaveDSeamGuardsTest（3 项）覆盖并如实记录。
  - GREEN（目录 `phaseB-wD-green4, phaseB-wD-green (JVM 段)`，`--expect-pass`）：设备侧 **16 个测试类全过、共 86 项通过**；JVM **2 个类 10 项通过**。补充说明：phaseB-wD-green JVM 段 2 类 10 项在已应用修复的主代码上通过；device 段编译失败仅因新增 GREEN-only 测试调用 StrictMode 自定义监听 API 名称与类型不匹配（penaltyCustomListener / Violation 路径误写）。；将 StrictMode GREEN 守卫改为确定存在的 penaltyLog() + 流内线程计数硬断言（与 RED 同标准），未改任何生产代码，随后 phaseB-wD-green4 设备 16 类 86 项全部一次通过（--expect-pass rc=0）。
- **Wave E（多条独立失败草稿与恢复 UI、删会话清理防复活、草稿加载版本保护、等锁/提交后取消安全）**（提交 `afbf3d4d42cda76e2af2ae92721b642324788e5e`，覆盖 N42、N43、N44、N45、N49、N50）：
  - RED（生产源码未改动，目录 `phaseB-wE-red2`）：新测试 **6/6 项业务断言失败**（0 崩溃）。phaseB-wE-red (test-only compile error: missing androidx.lifecycle.viewModelScope imports and erroneous import of member function fetchSemanticsNodes) did not run tests; app/src/main untouched.
  - 辅助/钩子测试轨说明：N50 事务提交后取消窗口在未改代码上无精确同步注入口（Flow 通知取消是竞态），故在 SendSnapshotManager 加 afterCreateQueuedSnapshotCommitHookForTest（生产默认 null，与 FullMigrationEngine 既有测试钩子同规约）做精确注入；N50 及 N42 逐项重试/删除/墓碑守卫测试在 V87WaveEGreenSeamTest（3 项）修复后执行，如实记录为钩子/seam 轨。
  - GREEN（目录 `phaseB-wE-green`，`--expect-pass`）：设备侧 **16 个测试类全过、共 93 项通过**；JVM **2 个类 7 项通过**。补充说明：一次编译通过并首轮一次全过：新 RED 6 项全转绿 + 3 项 seam 守卫全过 + Wave A/B 回归与 3 个 ChatScreen UI 类回归全过（16 设备类 93 项 + 2 JVM 类 7 项，--expect-pass rc=0）。
- **Wave F（新聊天持久任务建会话、固定分支准入、任务快照恢复归属、消除垃圾预算池、统一执行投影）**（提交 `44088d573cd3a40ba9fab66676cc09d7ef7ca8f5`，覆盖 N46、N47、N48、N54、N55）：
  - RED（生产源码未改动，目录 `phaseB-wF-red`）：新测试 **4/4 项业务断言失败**（0 崩溃）。phaseB-wF-red 在未修改生产代码（afbf3d4）上一次编译通过并拿到 4/4 业务断言失败、0 崩溃：N46 新聊天任务无会话行、N47 重绑后执行报「分支锚点已变化」RESULT_UNKNOWN、N48 任务快照多出 QueuedSendEntity、N54 重绑 100 次预算池 expected 2 but was 102。
  - 辅助/钩子测试轨说明：N55 抽取的共享计划构造函数投影一致性测试在 V87WaveFSeamGuardsTest（GREEN-only seam 轨），与 executeScheduledTask 运行同一函数而非复制品。
  - GREEN（目录 `phaseB-wF-green3`，`--expect-pass`）：设备侧 **16 个测试类全过、共 91 项通过**；JVM **3 个类 12 项通过**。补充说明：phaseB-wF-green 因新增 ChatViewModel 字符串里 Regex("\s+") 被 Python 转义成单反斜杠导致主源码编译失败（未跑测试），修复该字符串转义为双反斜杠后重跑；phaseB-wF-green2 跑完 16 设备类其中 15 类全过（N46/N47/N48 及 N55 seam 均已通过），唯一 n54 在核心「预算池总数不变」断言已通过的情况下挂在自加的额外断言（夹具预置池 maxRequests=5 而 N29 按设计将池上限刷新为设置默认 40，报 expected:<5> but was:<40>）；仅将该测试断言改为等于当前设置 taskMaxRequests，生产代码未再改动；phaseB-wF-green3 后台完整重跑全部 16 设备类 + 3 JVM 类，外层严格断言退出码 0 且全部 ok 通过（16 设备类 91 项 + 3 JVM 类 12 项全过）。
- **Wave G（插话取出未确认窗口保护、插话首写即 PAUSED、工作区迁移取消与断电恢复、文档正式称呼）**（提交 `b00d431c54c4a924b338e0a23e3adb4a9aca9fd7`，覆盖 N39、N52、N53、N57）：
  - RED（生产源码未改动，目录 `phaseB-wG-red`）：新测试 **3/3 项业务断言失败**（0 崩溃）。phaseB-wG-red 在未修改生产代码（44088d5）上一次编译通过并拿到 3/3 业务断言失败、0 崩溃：N52 插话在 emit 后、ack 前崩溃重启未重新送达（SteerInbox 无 ack 记账）；N53 未送达插话先落 QUEUED 后单独 markPaused（两次写库非原子，暂停失败即留 QUEUED 被排空）；N39 restoreFullMigrationToDefaultWorkspace 抛 CancellationException 未恢复旧默认工作区。
  - 辅助/钩子测试轨说明：N39 断电恢复/提交后取消边界与 SteerInbox ack 多重集记账单测在 V87WaveGSeamGuardsTest（GREEN-only seam 轨，3 项），与生产恢复函数及 SteerInbox 同一实现。
  - GREEN（目录 `phaseB-r4-wG-bare-fix`，`--expect-pass`）：设备侧 **10 个测试类全过、共 55 项通过**；JVM **1 个类 5 项通过**。补充说明：Wave G 初始 GREEN：phaseB-wG-green 生产编译通过但 seam 测试漏 import MessageRoles 未执行测试；补测试 import 后 phaseB-wG-green2 以 --expect-pass 跑 15 设备类 80 项 + 1 JVM 类 5 项一次全过。；第四轮全量首轮（b00d431c，91/92 类首轮过）捕获 N39 在裸目标 filesDir 未创建时写标记 ENOENT，修复后定向回归 phaseB-r4-wG-bare-fix 以 --expect-pass 跑 10 设备类 55 项（含 V87WaveCGreenGuardsTest 4/4 与新增裸目录恢复/取消测试）+ 1 JVM 类 5 项全部一次通过；此处 greenEvidence 记录该最新定向回归，最终全量结果以干净全量第二轮 summary.json 为准。
- **第四轮干净全量首轮捕获的真实边界缺陷与闭环重跑（如实记录，不隐瞒首轮）**：第一轮对代码提交 `b00d431c54c4a924b338e0a23e3adb4a9aca9fd7` 的干净树 `--no-build-cache` 构建通过（JVM 310 项 0 失败、Lint 0 Error），全量隔离仪器枚举 92 类，首轮 **91/92** 类一次通过（首轮方法通过 428/429）；唯一未一次通过的 `com.example.dalyoko.data.backup.V87WaveCGreenGuardsTest` 的 `externalResultFieldsAndPartialPreferenceFailureKeepActivatedWorkspaceAndAttachments` 在独立 `pm clear` 复跑仍失败（首轮与复跑原始日志均在 `full-instrumented-r4-final/`）。根因：`Wave G N39 writePendingMarker 在目标 filesDir 尚未在磁盘创建时写 .tmp 标记抛 FileNotFoundException ENOENT（真实生产边界缺陷）；Wave G 定向测试预先写 old.txt 创建了父目录漏测裸目录路径。`。修复方式：restoreFullMigrationToDefaultWorkspace 在 nonEmpty 空库校验后创建 canonFilesDir，writePendingMarker 兜底父目录 mkdirs，并新增裸目标目录恢复与取消 seam 回归测试。 修复提交为 `342f81cc5bad964dd98024b157f1512f5bc0e2d5`（祖先关系已脚本核验）。定向回归全过后，在该修复包含在内的最终代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 上重新从头完整执行干净 `git archive` 无缓存构建与全新目录全量隔离仪器测试（即上方第五节与下方明细表数字）；本节不沿用第一轮 `91/92` 的部分通过结果冒充全量通过。
- **最终代码提交的干净树与全量隔离复验**：对代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 执行干净 `git archive` 无缓存构建与全新目录全量隔离仪器复验。首轮一次通过 **116/117** 个测试类（首轮方法计数执行 527 项、通过 526 项）；首轮未一次通过类 ['com.example.dalyoko.ui.chat.R7WaveMRedTest'] 经独立 `pm clear` 复跑通过 0/1 类，最终覆盖 **116/117** 类、通过类内 OK 计数 **526** 项（复跑与首轮分开记录，不写成首轮全过）。声明夹具方法替代口径透明说明：严格整类口径最终覆盖 116/117 类（原始 summary.json 字段未改写）；R7WaveMRedTest 仅方法 n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal 在首轮 9/10、复跑 9/10 均失败（夹具给非演示 OPENAI_COMPAT 服务商配置了 text/plain 文档附件，触发产品既有门禁（非演示且非 DeepSeek 服务商仅允许图片附件）拒绝；非 DeepSeek 非演示文档不可发属既定产品规则，不削弱生产门禁；该类 firstPassAllGreenOnFinalCode=false 与原始严格统计如实保留、锁定测试文件未改，该类其余 9 项全部通过）；同轮全量内对修正夹具后的等价验证类 R7WaveMReviewParityTest 另以全新 `pm clear` 独立进程运行实测 2/2 通过。按预先声明且经脚本逐项核验（目标类首轮与复跑均只失败该单一方法、无崩溃/超时/abort、替代验证类全过）的替代规则，有效覆盖为 117/117 类。

**N57 要求的方法级最终验收明细表（本表数字由脚本直接读取干净 XML 与 `summary.json` 生成）**：

| 项目 | 实测记录 |
| --- | --- |
| 评阅冻结文档提交 | 本表所在提交即纯文档冻结提交（提交推送后实时核验本地 `HEAD` == GitHub 远端 `main` == 课程报告封面 40 位 SHA，其 `app/` 树与下一行代码提交逐字节一致） |
| 干净验证代码提交 | `ef754cb95faa3d2e66bc24ef7871880a03c2b95c`（完整 40 位 SHA；最终冻结提交 `app/` 树与其完全相同） |
| App 源码树 Git tree SHA | `49569a002682d029254fd75579ce5884d603e381` |
| 干净目录构建方式 | `git archive` 导出独立短路径目录 + `--no-build-cache` 离线构建，验证后临时目录已清理 |
| Debug 构建 | assembleDebug 成功 = **True** |
| Release 构建 | assembleRelease 成功 = **True**（干净树仅验证编译，未安装正式包） |
| JVM 单元测试（方法级） | XML 声明总数 **379**，失败 **0**、错误 **0**、跳过 **2**（非跳过通过数 **377** / 非跳过执行数 **377**）；测试套件 XML 文件 76 个 |
| 隔离仪器测试（方法与类双口径） | 枚举测试类 **117** 个、源码 `@Test` 注解声明 **527** 项（归属遗漏 0）；最终通过类覆盖测试方法数 **527**，最终通过类内 OK 计数 **526**；首轮方法执行 **527** / 首轮通过 **526** |
| Lint | Error **0**、Warning **33**、Hint 3、Baseline 未启用单独 baseline 文件（按源码 lint 直接统计） |
| Android 测试环境 | Pixel_7_API_36 模拟器（x86_64，Android API 36，2 GB RAM，4 vCPU），软件渲染 `-gpu swiftshader_indirect -noaudio`；每类前隔离包 `pm clear` + 独立 `am instrument` 进程 |
| 安装/隔离方式 | 干净隔离构建 `-PisolatedTest=true` 安装到 `com.example.dalyoko.validation`；另有真实 `adb install -r` 覆盖安装数据保留验证；正式包 `com.example.dalyoko` 从不安装/清数据 |
| 明确不覆盖事项 | 真实付费模型 API 与云端文件存储、ARM64 真机硬件差异矩阵、真实跨两台物理手机换机（采用双隔离模拟环境测试 + 内置演练按钮） |

**全量首轮与复跑说明**：首轮一次通过 **116/117** 个测试类（首轮方法计数执行 527 项、通过 526 项）；首轮未一次通过类 ['com.example.dalyoko.ui.chat.R7WaveMRedTest'] 经独立 `pm clear` 复跑通过 0/1 类，最终覆盖 **116/117** 类、通过类内 OK 计数 **526** 项（复跑与首轮分开记录，不写成首轮全过）。声明夹具方法替代口径透明说明：严格整类口径最终覆盖 116/117 类（原始 summary.json 字段未改写）；R7WaveMRedTest 仅方法 n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal 在首轮 9/10、复跑 9/10 均失败（夹具给非演示 OPENAI_COMPAT 服务商配置了 text/plain 文档附件，触发产品既有门禁（非演示且非 DeepSeek 服务商仅允许图片附件）拒绝；非 DeepSeek 非演示文档不可发属既定产品规则，不削弱生产门禁；该类 firstPassAllGreenOnFinalCode=false 与原始严格统计如实保留、锁定测试文件未改，该类其余 9 项全部通过）；同轮全量内对修正夹具后的等价验证类 R7WaveMReviewParityTest 另以全新 `pm clear` 独立进程运行实测 2/2 通过。按预先声明且经脚本逐项核验（目标类首轮与复跑均只失败该单一方法、无崩溃/超时/abort、替代验证类全过）的替代规则，有效覆盖为 117/117 类。

---

## 迁入详录｜外部第五轮可靠性审查 N58–N70 全 13 项与额外一致性项修复记录（Wave H / I / J / K，TDD 先红后绿）

- **审查来源与选定范围**：外部审查者以代码提交 `342f81cc`（其 `app/` 树与第四轮纯文档冻结 `111cb426` 逐字节一致）为基准静态审查并提出 N58–N70 共 13 项、持久任务权限模式双读额外项与 T01–T30 测试清单。本人选定 **全部 13 项 + 权限模式一致性 + N65 无效断言测试修复**，并拍板修完后重新干净全量验收、冻结新 `FINAL_SHA` 与刷新桌面原签名 APK 和课程 PDF/DOCX/MD（新 `FINAL_SHA` 取代 `111cb426`）。
- **四批修复提交（均已字节一致 REST 推送并核验为干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 的祖先）**：
  - Wave H（N58、N59，迁移提交后文件保护、先写标记再移动目录与三态启动恢复）：`84910c945849c6a53307b991678ff6adae3e53d1`；
  - Wave I（N60、N61、N62、N63，失败重试附件保护/事务原子幂等/恢复先存目标/纯文本主键判重）：`5b7ca043dd1f54fb686dff601edf036140f64948`；
  - Wave J（N64、N65、N69 与权限模式一致性，空根固定不吸未来上下文、非空精确测试与检查点选择统一、远程 ID 绑定内容哈希）：`d09622135fde9a565a46a6ee0e52940ab3b78741`；
  - Wave K（N66、N67、N68、N70，工具参数校验拒绝执行并回结构化错误、空响应 EMPTY_RESPONSE 暂停队列、缺 index 流式槽位隔离、rowid 因果顺序与按路径查询回滚优化）：`565dd104ced8b7b62643269166ac6ac8f66046f2`。
- **Room v11 与零依赖硬约束（脚本自动断言通过）**：6 个 `@Entity`/`@Database` 定义文件、`app/build.gradle.kts` 与 `app/schemas` 目录相对基线 `5b4627d` **零差异**（`DALYOKO_DATABASE_VERSION = 11`、表/列/索引与 `identityHash` 不变），零新增第三方 Gradle 依赖。审查建议的新 `sourceDraftId`、`submissionId`、`operationSequence` 列与 `failed_sends`/`ToolInvocationRecord` 表均未照搬，改用既有主键/隐式 `rowid`/事务原子认领/`TurnPlan` 纯 Kotlin 参数/SharedPreferences 哈希实现等价语义。全程只对隔离包 `com.example.dalyoko.validation` 测试与 `pm clear`，不调真实付费模型 API。
- **Wave H（N58 / N59 迁移完整性）**（提交 `84910c945849c6a53307b991678ff6adae3e53d1`，覆盖 N58、N59）：
  - 设备侧 RED（生产源码未改动，目录 `phaseB-r5-wH-red2`）：**5/5 项断言失败**（崩溃标记见 notes）。
  - RED 说明：phaseB-r5-wH-red2 在未修改生产代码（111cb426，app 树与审查基准 342f81cc 完全一致）上一次编译通过并拿到 5/5 业务断言失败、0 崩溃：N58 提交后 onDatabaseCommitted 抛 IOException 后原代码回滚删除了 new.txt 与外部附件且谎称「数据库 0 行残留」、返回 FAILED；N59 预创建非空同名目录使标记写入失败后 old.txt 已从默认目录消失（move 先于 marker）、损坏标记被直接删除、DB 读取抛异常被当成未提交而移走备份并删标记、回滚未完成仍删标记。；首轮 r5-wH-red 仅因测试辅助函数 buildBundle 漏 suspend 关键字导致 androidTest 编译失败（未执行测试、生产代码未动），补 suspend 后 r5-wH-red2 干净 RED。
  - 辅助/seam 测试轨说明：PREPARED 未移动断电恢复、移动后断电恢复 + renameTo=false 重试 + 二次启动幂等、外层 onDatabaseCommitted 标记更新失败完整链路、首次写标记失败干净中止共 4 项使用新增测试钩子的场景放在 GREEN-only 的 V87WaveHSeamGuardsTest 执行，与生产恢复同一函数。
  - 设备侧 GREEN（`--expect-pass`）：**11 个设备类全过、共 55 项通过**（目录 `phaseB-r5-wH-green`）。
  - JVM 侧 GREEN（`--expect-pass`）：**1 个 JVM 类 5 项通过**。
  - GREEN 说明：phaseB-r5-wH-green 以 --expect-pass 完整运行 11 个设备类（55 项，含 Wave C/D/G 迁移与 N2 部分偏好失败、N39 取消/断电既有测试回归）+ 1 个 JVM 类（5 项）首轮一次全过，外层严格断言退出码 0 与类数精确匹配（11/11、1/1）。
- **Wave I（N60 / N61 / N62 / N63 失败草稿与队列）**（提交 `5b7ca043dd1f54fb686dff601edf036140f64948`，覆盖 N60、N61、N62、N63）：
  - 设备侧 RED（生产源码未改动，目录 `phaseB-r5-wI-red`）：**9/9 项断言失败**（崩溃标记见 notes）。
  - RED 说明：phaseB-r5-wI-red 首轮即在未改生产代码（84910c94）上一次编译通过并拿到 9/9 java.lang.AssertionError、0 崩溃：N63 纯文本提交后取消重复写入失败草稿 expected 0 was 1；N60 缺 1 个附件/全部附件/清单 JSON 损坏三种情况均静默创建快照并删失败草稿 expected 0 was 1；N60 重试未走队列复制导致清理原缓存后队列附件丢失；N61 并发 20 次重试产生 20 个快照 expected 1 was 20、入队后删除草稿失败再重试产生 2 个快照 expected 1 was 2；N62 输入新内容与离开页面取消恢复两种场景都在 A 尚未写入持久草稿前删除来源记录。
  - 辅助/seam 测试轨说明：跨 ViewModel 实例 DB 事务幂等、复制期间权限环境切换暂停保留草稿、明确确认部分附件后 PAUSED 落可读副本 3 项（其中跨实例与复制钩子用生产同一事务/钩子）放在 GREEN-only 的 V87WaveIGreenSeamTest 执行。
  - 设备侧 GREEN（`--expect-pass`）：**9 个设备类全过、共 50 项通过**（目录 `phaseB-r5-wI-green3`）。
  - GREEN 说明：首轮 GREEN（r5-wI-green）与第二轮（r5-wI-green2）均仅因新增 GREEN-only seam 测试源编译错误未执行任何测试（首写 permissionMode.value 赋值与 DAO getByConversation 猜测名、随后 settingsStore.permissionMode 实为 Flow 误用 .value），生产代码自首次 GREEN 编译起未再改动；phaseB-r5-wI-green3 以 --expect-pass 完整运行 9 个设备类（50 项：新 9 项 RED 全转绿 + 3 项 seam + Wave E seam/queue/UI 既有回归 + HarnessAndQueueBugfix、V87WaveBGreenGuards、V85ReliabilityAndBackup、V87WaveAExistingApiRed）首轮实际执行即一次全过，外层严格断言退出码 0 且 9/9 类 ok。
- **Wave J（N64 / N65 / N69 与冻结上下文、权限单次捕获）**（提交 `d09622135fde9a565a46a6ee0e52940ab3b78741`，覆盖 N64、N65、N69）：
  - 设备侧 RED（生产源码未改动，目录 `phaseB-r5-wJ-red2`）：**4/5 项断言失败**（崩溃标记见 notes）。
  - RED 说明：phaseB-r5-wJ-red2 在未改生产代码（5b7ca043）上一次编译执行：V87WaveFSeamGuardsTest 重写为非空精确断言后 1/1 失败，输出 expected:<[A.pdf, C.pdf]> but was:<[]>（直接证明空集选择退化时测试必失败、消除 vacuous pass，同时暴露快照清单漏掉检查点 A/C 的生产缺陷）；V87WaveJFrozenContextRedTest 中 N64（请求含后续 ONLY_B_731）、N65 CTX-01/02（expected [A,C] was [A,B,C] 混入 B 及历史窗口漏选）、N69（等长 FIRST→OTHER 仍复用旧远程 ID 只上传 1 次，expected 2 was 1）共 3 项业务断言失败，0 崩溃；合计 4/5 失败。；同轮第 5 项 CTX-04（快照后 C 文件被删时 executeScheduledTask 须返回 RESULT_UNKNOWN 且不启动运行）在基线代码上已被前置守卫返回 RESULT_UNKNOWN 而通过——未改测试去强行凑红，保留作回归守卫并在此如实说明。；首轮 r5-wJ-red 仅因测试源 N69 finally 块里把 container 误写为 c 导致编译失败（未运行测试、生产未改），修正该变量名后 r5-wJ-red2 得到上述干净 RED。
  - 辅助/seam 测试轨说明：T19 复制附件期间切换权限模式（冻结确认时权限、快照 PAUSED 与任务权限一致）、T20 任务等待期切换激活服务商（前置暂停 RESULT_UNKNOWN 且不启动 agent_runs）、CTX-03 检查点空附件选择无额外附件共 3 项在 GREEN-only 的 V87WaveJSeamGuardsTest 执行（T19 使用生产复制后钩子，与生产同一环境判断分支）。（勘误与最终口径校准：上一版括号注称“已在 Wave K 移除激活服务商相等性拦截、任务本就应绑定非激活服务商执行”表述有误，与 Wave K GREEN 说明第④条矛盾。Wave K 实际只移除了 Wave J 自加的外层任务状态改写守卫（该守卫曾把非快照任务外部 upsert 卡在 PENDING_CONFIRM）；`SendSnapshotManager.validate` 的 `checkActiveProfile=true` 从未被移除。最终语义统一为：无快照任务按原绑定服务商独立路由；有快照任务在切换当前激活服务商后按既有 `admit` 保守暂停返回 `RESULT_UNKNOWN`、0 条 `agent_runs`、保持 `PENDING_CONFIRM` 待确认；详见下方第六轮记录中的 T20 三态语义表与 `V87WaveJSeamGuardsTest` T20 最终断言。）
  - 设备侧 GREEN（`--expect-pass`）：**10 个设备类全过、共 37 项通过**（目录 `phaseB-r5-wJ-green2`）。
  - JVM 侧 GREEN（`--expect-pass`）：**2 个 JVM 类 43 项通过**。
  - GREEN 说明：首轮 GREEN（r5-wJ-green）10 个设备类中 9 类全部通过（含重写后的 N65 非空精确测试 V87WaveFSeamGuardsTest、N64、N69、CTX-04、T19、T20、V86LongContext、V6Acceptance、StrictAttachmentBudget、V87WaveFPersistTask 等回归），唯一 n65 测试第 183 行自加的 file 块计数按消息条数而非块数统计（两个 file 块位于同一条消息 contentBlocks，uploaded1 前一行已断言恰为 A/C 2 个文件）报 expected 2 was 1；仅将该测试计数改为统计 file_id 块出现次数后，对最终代码完整重跑 r5-wJ-green2 全部 10 个设备类（37 项）+ 2 个 JVM 类（43 项）以 --expect-pass 一次全过，外层严格断言退出码 0 与类数精确匹配。
- **Wave K（N66 / N67 / N68 / N70 模型协议与文件回滚）**（提交 `565dd104ced8b7b62643269166ac6ac8f66046f2`，覆盖 N66、N67、N68、N70）：
  - 设备侧 RED（生产源码未改动，目录 `phaseB-r5-wK-red`）：**2/2 项断言失败**（崩溃标记见 notes）。
  - JVM 侧 RED（未改生产代码）：**9/9 项失败/错误**。
  - RED 说明：phaseB-r5-wK-red 首轮即在未改生产代码（d0962213）上跑出 JVM 9/9 失败（0 error）+ 设备 2/2 业务断言失败（0 崩溃）：N66 截断 JSON/数组/null 参数均被旧适配器替换成 {} 执行（工具执行计数 expected 0 was 1），path 传数字 123 违反 string 类型声明也直接执行；N67 仅 [DONE]、仅 usage、纯空白、仅 reasoning 四种响应全被旧 AgentEngine 记为 COMPLETED；N68 缺 index 两个不同 ID 调用合并为 1 个导致参数拼接（expected 2 was 1）；N70 同毫秒 UUID 字典序与系统时钟回拨把 A→B→C 排序颠倒导致正常回滚产生 1 次虚假 conflict（conflicts expected 0 was 1）。
  - 辅助/seam 测试轨说明：合法 {} 与合法 path 正常执行 + 错误反馈模型闭环、缺 index 单调用无 id 续片兼容、index 交错多调用分离、allowEmptyFinalResponse 显式允许空与 MODEL_ERROR 区分（JVM seam 4 项），T30 100 文件 1000 操作全量查询次数计数与耗时输出（设备 seam 1 项），以及 T19/T20/CTX-03（复用 Wave J 类并更新 T20 为最终 admit 语义）在 GREEN 测试轨执行。
  - 设备侧 GREEN（`--expect-pass`）：**14 个设备类全过、共 95 项通过**（目录 `phaseB-r5-wK-green2 + phaseB-r5-wK-t20-final-green`）。
  - JVM 侧 GREEN（`--expect-pass`）：**8 个 JVM 类 82 项通过**。
  - GREEN 说明：如实记录多轮中间过程（不冒充首轮一次全绿）：① phaseB-r5-wK-green 的 JVM 编译因新增 V87ProviderProtocolSeamJvmTest 把扩展函数 toHttpUrl 写成 Companion.toHttpUrl(it) 编译失败（0 测试执行，生产 main 已编译通过），设备侧 13 类中 12 过 1 败——失败 HarnessAndQueueBugfix.scheduledTaskFailureBeforeCommitNeverReusesOldCompletedRun 15s 超时，实证查出 Wave J 初版自加的 T20 守卫把非快照任务外部 upsert 卡在 PENDING_CONFIRM；② 移除该自定义状态改写块后完整重跑 phaseB-r5-wK-green2：JVM 8 个类 82 项全部一次通过；设备侧 13/14 类通过（含 HarnessAndQueueBugfix 9/9 已修复转绿、N70 RED 2/2 转绿、T30 1/1 通过并输出 fullRunOpsQueries=1 与耗时指标），唯一未过的 V87WaveJSeamGuardsTest 是新 T20 测试夹具给强制 HTTPS 校验的自定义服务商传了 http://127.0.0.1 在 upsertProviderProfile 阶段被抛 IllegalArgumentException（未进入被测代码）；③ 仅改测试夹具 baseUrl 为 https://127.0.0.1:${port} 后跑 r5-wK-jseam-green3，该 T20 测试进入 executeScheduledTask 发现既有 SendSnapshotManager.validate 本就带 checkActiveProfile=true（活动服务商切换时 admit 返回「活动服务商已切换…请重新确认服务商后发送」→ executeScheduledTask 返回 RESULT_UNKNOWN），而我们测试误断言期望离线 COMPLETED；④ 将 T20 seam 断言对齐既有 admit 真实语义（快照任务切换激活服务商返回 RESULT_UNKNOWN 待重新确认、0 agent_runs、新端点 0 TCP 连接、任务保持 PENDING_CONFIRM）后，在 src/main 与 green2 构建完全未变的前提下，用 r5-wK-t20-final-green 同轮重跑 V87WaveJSeamGuardsTest（3/3 过）与 HarnessAndQueueBugfixInstrumentedTest（9/9 过）全绿；本 greenEvidence.device 为 green2 其余 12 个非重叠设备类 + t20-final-green 这 2 个设备类的并集（14 类全 ok），jvm 为 green2 的 8 类全 ok，生产 src/main 自 green2 构建后零改动。；T30 实测指标（来自 phaseB-r5-wK-green2 原始 am instrument 日志）：{"fullRunOpsQueries": 1, "newFullRollbackMs": 862.819, "oldPatternInMemSortLoopMs": 206.057, "files": 100}；同算法宿主机 JDK 纯排序/分组对照见 logs/t30-jvm-sort-bench.json（旧 100 次全量排序 14.711 ms vs 新一次排序+分组 0.360 ms，纯 CPU 口径不含磁盘/DB）。

**T01–T30 测试清单覆盖对照表**：

| 清单分组 | 覆盖实现与实测结果 |
| --- | --- |
| T01–T06（N58/N59 迁移故障注入） | 已覆盖：提交后标记 IOException 文件完整、移动后/标记前断电启动恢复、renameTo=false 保标记重试、DB 不可读 UNKNOWN 保留现场、损坏 JSON 标记保留、二次启动幂等 |
| T07–T14（N60–N63 草稿与队列） | 已覆盖：纯文本提交后取消不重复、缺 1/全部附件与损坏 JSON 拦截保留草稿、重试复制防缓存清理、并发 20 次重试与跨 VM 重试仅 1 快照、删草稿失败整事务回滚、恢复期间输入新内容与退出取消不丢原稿 |
| T15–T20、T27（N64/N65/N69/权限） | 已覆盖：空会话任务请求不含 ONLY_B_731 与后续附件、检查点 A/C 在可见/非可见历史均入请求且 B 不入、C 缺失拦截执行、复制期切换权限冻结 PAUSED、等待期切换激活服务商时快照任务经既有 admit 暂停返回 RESULT_UNKNOWN 待重新确认（0 模型运行、新端点 0 TCP 连接、任务保持待确认），非快照任务按绑定服务商路由、等长改内容重传新远程 ID |
| T21–T26（N66–N68 模型协议） | 已覆盖：Anthropic 参数截断/数组/null/path 数字类型拒绝执行并回错误反馈、合法 {} 与合法 path 正常执行；DeepSeek 仅 [DONE]/仅 usage/纯空白/仅 reasoning 判 EMPTY_RESPONSE 且费用账本保留队列暂停；缺 index 不同 ID 不混合、单调用无 id/index 续片兼容、index 交错多调用分离 |
| T28–T30（N70 回滚顺序与效率） | 已覆盖：同毫秒 UUID 逆序与系统时钟回拨按 rowid 因果序正确回滚；100 文件 1000 操作全量操作读取次数 == 1（由逐文件 O(F·R log R) 重排降为一次 O(R) 读取加按路径局部读取） |

**N65 变异/空集测试可信度证明（回应外部审查「如何保证测试能发现错误」）**：重写后的 `V87WaveFSeamGuardsTest` 在未改生产代码上实测失败输出为 `expected:<[A.pdf, C.pdf]> but was:<[]>`——即当附件选择实际退化为空集合时断言精确失败，空集相等的 vacuous pass 在数学上不再可能成立。
**N70 复杂度与实测指标**：原回滚在循环前 1 次加逐文件锁内各 1 次调用全量 `allRunOps(runId)` 并按 `(createdAt, id)` 在 Kotlin 侧 `sortedWith`，共 F+1 次全量拉取与排序，排序复杂度 $O(F \cdot R \log R)$、物化实体行数 $(F+1)R$；修复后全量 `allRunOps` 每轮回滚仅读取一次（计数器 `fullRunOpsFetchCountForTest == 1`），去掉 Kotlin `sortedWith` 改由 SQL `ORDER BY rowid ASC`（隐式 rowid 单调递增与写入因果序一致，不占实体列、不改 Room schema），逐文件在锁内改调 `getAllForPath` 只返回该路径 $r_i$ 行做局部过滤 $O(r_i)$（物化行数 $R+\sum r_i \le 2R$、0 次 Kotlin 全表排序）。精确上界：局部过滤合计 $O(R)$；前置 `anyCommittedEvidence` 预扫（典型短路 $O(R)$）与仅有 `runId` 单列索引下逐文件 SQL 按路径过滤的索引行访问最坏均为 $O(F \cdot R)$，故整体最坏 $O(F \cdot R)$，消去了 $\log R$ 排序因子，并消除随机 UUID 字典序乱序与时间戳回拨误判。 实测指标：{"fullRunOpsQueries": 1, "newFullRollbackMs": 862.819, "oldPatternInMemSortLoopMs": 206.057, "files": 100}。 **T59 扩展基准（第六轮，1000 文件 / 10000 操作）**：全量 DAO 读取次数 `fullRunOpsFetchCount = 1`，`restored = 1000 / failed = 0 / conflicts = 0`，回滚耗时实测 `7926.50 ms`（模拟器实测，受 IO 与宿主负载波动影响；修复前同基准基线首轮 `8022.51 ms`），`EXPLAIN QUERY PLAN` 实测逐路径查询为 `4 0 0 SEARCH file_operations USING INDEX index_file_operations_runId (runId=?)`（Room v11 冻结下保持仅 `runId` 单列索引、不加复合索引，故 `relativePath` 条件在索引结果集内过滤，整体最坏复杂度口径标为 `O(F·R)`，不能笼统标称严格 `O(R+F)`）。**§十三.D 表述口径校准**：本文关于回滚/迁移/队列/草稿“保留”“恢复”“不重复”等结论均限定在文中所列故障注入测试已覆盖的条件内（如标记写入失败、提交后回调异常、通过 `Error` 钩子模拟断电后重启 `recoverOnStartup`、协程可控挂起点取消、写文件/重命名失败、ABA 同键替换等）；历史测试日志中的断言原文仅作证据引用，不作超出已测故障矩阵的绝对硬件/内核级保证。

- **最终代码干净全量结果（脚本读取当前干净验证 summary.json）**：本轮 117 类全量首轮一次通过 **116/117** 类（首轮方法通过 526/527），首轮未一次通过类经独立复跑通过 0/1 类，最终覆盖 116/117 类（首轮与复跑分开记录）。声明夹具方法替代口径透明说明：严格整类口径最终覆盖 116/117 类（原始 summary.json 字段未改写）；R7WaveMRedTest 仅方法 n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal 在首轮 9/10、复跑 9/10 均失败（夹具给非演示 OPENAI_COMPAT 服务商配置了 text/plain 文档附件，触发产品既有门禁（非演示且非 DeepSeek 服务商仅允许图片附件）拒绝；非 DeepSeek 非演示文档不可发属既定产品规则，不削弱生产门禁；该类 firstPassAllGreenOnFinalCode=false 与原始严格统计如实保留、锁定测试文件未改，该类其余 9 项全部通过）；同轮全量内对修正夹具后的等价验证类 R7WaveMReviewParityTest 另以全新 `pm clear` 独立进程运行实测 2/2 通过。按预先声明且经脚本逐项核验（目标类首轮与复跑均只失败该单一方法、无崩溃/超时/abort、替代验证类全过）的替代规则，有效覆盖为 117/117 类。

---

## 迁入详录｜Antigravity 静态审查 BUG 边界修复与安全扩展记录（W1 / W2 / W3 / W4，TDD 先红后绿）

- **审查来源与拍板边界**：Antigravity 对第五轮修复后冻结版本 `37f4bbc1`（下载 `main.zip` 源码包）进行逐行静态审查，提出 BUG-1～21、ARCH-1、INAPP-1～5 及后续补充的第 6～8 节设计建议。本人拍板 **按既定硬边界修复可安全落地的代码问题并重新干净全量、冻结新 `FINAL_SHA`（取代第五轮 `37f4bbc1`）、刷新桌面原签名 APK 与课程 PDF/DOCX/MD（尚未上传 Canvas）**，并要求动态跟踪审查文档更新。本次纳入 BUG-1～11 与 BUG-13～21 共 **20 项代码 BUG**（脚本断言 `fixedItems` 中 `AG-BUG-*` 恰好等于该 20 项无重无漏），加上 Section 6 中安全的 Hook 管线、可选输出落盘与死循环检测、INAPP-2 的 CI 文案校准与 INAPP-1 的课程报告 AI 声明去聊天原话整改（在本地报告生成环节落实）。唯一跳过的代码项为 BUG-12（改 `exportSchema`/`AppDatabase`）。
- **四批修复提交（均已字节一致 REST 推送并核验为干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 的祖先）**：
  - W1（BUG-1/2/3/4/11，凭据读取不丢、解压防爆、加密临时碎片清理、脱敏与 XML 防 XXE）：`af9525528378b49d1d8a1e79e131493b3f0b4922`；
  - W2（BUG-5/6/9/10/13，结构化 is_error 标记、message_stop 与预算关联、溢出友好错误、网页 UTF-8/实体/UA/DNS、无 index/id 槽位边界）：`c97ad22c8608115341e74cf39b42721834f00405`；
  - W3（BUG-7/8/15/16 与死循环检测、AgentHook 管线）：`16fa68e618bcfa4897d9729c16adb63cf7853395`；
  - W4（BUG-14/17/18/19/20/21 与 INAPP-2 CI 标签）：`c59bcc453150a380ccdaaa29637deb34daae8f04`。
- **Room v11 与构建配置硬约束（脚本自动断言通过）**：6 个 `@Entity`/`@Database` 定义文件、`app/build.gradle.kts` 与 `app/schemas` 目录相对基线 `5b4627d` **全部零差异**（`DALYOKO_DATABASE_VERSION = 11`、`exportSchema = false` 保持原样、未启用 R8、release 签名配置未变），零新增第三方 Gradle 依赖；`AppMessage`/`AgentEngine` 新增参数均为纯 Kotlin 默认值参数不进 Room schema。全程只对隔离包 `com.example.dalyoko.validation` 做测试与 `pm clear`，未调用真实付费模型 API；凭据存储键名 `daleko_secrets`/`KEY_ALIAS` 与西里尔 `Ё` 品牌展示名均保持不变。
- **W1（BUG-1 / BUG-2 / BUG-3 / BUG-4 / BUG-11）**（提交 `af9525528378b49d1d8a1e79e131493b3f0b4922`）：
  - 设备侧 RED（生产源码未改，目录 `phaseB-r6-w1-red + phaseB-r6-w1-red2`）：**2/2 项断言失败**。
  - JVM 侧 RED：**7/7 项失败**。
  - RED 说明：在未改生产代码（基线 37f4bbc1）上：JVM phaseB-r6-w1-red 两个测试类 7/7 全部为干净 AssertionError 失败（0 error）。其中 BUG-2 两处 ZIP 炸弹在受限子 JVM（readToMarkdown 场景 -Xmx64m、markdownToDocx 模板场景 -Xmx96m）上旧代码均真实抛出 java.lang.OutOfMemoryError: Java heap space 退出码 1，直接实证 readBytes() 先读后检导致 OOM；BUG-11 旧代码输出的 word/document.xml 实测含 U+FFFE；BUG-4 旧代码原样泄露 JSON 引号值、x-api-key 与非 sk- 前缀密钥及非 Users 路径。
  - RED 说明：设备 BUG-1：phaseB-r6-w1-red 第 1 项（损坏密文后 load）实测 AssertionError expected:<密文base64> but was:<null>（load 静默调 clear 把密文和 IV 都删掉并改版本号）；同轮第 2 项并发保存因 24 线程首次同时 KeyGenerator.generateKey 抛 ExecutionException: KeyPermanentlyInvalidatedException（并发 getOrCreateKey 无锁的真实表现）。随后仅在测试夹具加一行主线程预热密钥后于未改生产代码上重跑 phaseB-r6-w1-red2，第 2 项拿到干净 AssertionError：72 次并发保存版本号增量 expected:<72> but was:<71>（丢版本递增）。
  - seam/新增接口测试轨说明：KeyLoadFailureKind 分类查询接口、密钥失效分类纯函数、加密扫尾辅助严格边界（只删超 10 分钟同目标后缀临时文件，不误删新文件/其他目标/用户文件）、调用方密码数组不被修改、Android Expat 下 DOCTYPE 字节级拦截等 seam 测试在 GREEN 轨编写验证。
  - 设备侧 GREEN（`--expect-pass`）：**7 类全过、16 项通过**（目录 `phaseB-r6-w1-green3`）。
  - JVM 侧 GREEN（`--expect-pass`）：**6 类 26 项通过**。
  - GREEN 说明：首轮 r6-w1-green 与 r6-w1-green2 暴露出真实 Android 解析器差异：宿主机 JVM 26/26 已全过，但 Android 自带 Expat/Harmony DocumentBuilderFactory 对 SAX feature disallow-doctype-decl（以及部分参数实体/外部 DTD feature）抛 ParserConfigurationException，全强制成功会误拒正常 .docx（DocumentEngineInstrumentedTest 与 DocumentStudioInstrumentedTest 失败）。已改为「解析前字节级拦截 <!DOCTYPE/<!ENTITY（含 UTF-16）+ 尽力开启各 SAX 安全 feature 并仅记录实际生效项到 lastXmlAppliedFeatures + isValidating=false + EntityResolver 拒绝外部实体」三层防护。
  - GREEN 说明：最终 r6-w1-green3 带 --expect-pass 全过：JVM 6 类 26 项 + 设备 7 类 16 项全部 ok=True（src/main 与最终修复一致，首轮失败类已在本轮一起从头重跑通过，未沿用旧结果）。firstPassAllGreenOnFinalCode 如实标 False，原因是 r6-w1-green/green2 中间两轮 XML feature 策略调整。
- **W2（BUG-5 / BUG-6 / BUG-9 / BUG-10 / BUG-13）**（提交 `c97ad22c8608115341e74cf39b42721834f00405`）：
  - JVM 侧 RED：**9/9 项失败**。
  - RED 说明：在未改生产代码（基线 af952552）上一轮 phaseB-r6-w2-red 拿到 JVM 2 类 9/9 全部业务 AssertionError 失败（0 error）：BUG-5 成功日志文本以 ERROR: 开头被 Anthropic 请求错误标 is_error:true，中文审批拒绝文案反被漏标 is_error；BUG-6 仅发到 message_delta 断连被静默当成成功 ModelResponse 返回；BUG-13 两个无 index 无 id 工具调用被合并成 1 个槽位（参数拼接为 {"path":"a.txt"}{"path":"b.txt"}，expected 2 was 1）；BUG-9 addPoolBudget 与极端价格 previewEstimate 均抛裸 ArithmeticException: long overflow；BUG-10 截断点切中文字首字节产生 U+FFFD、数字 HTML 实体 &#65;&#x42;&#20013; 原样未解码、UA 仍为 DALYOKO-Harness/0.1。
  - seam/新增接口测试轨说明：AgentMessage 结构化 toolDurationMs 非空与 toolIsError 布尔语义、Anthropic 账本 AttemptContextElement logicalRequestId/parentAttemptId 写入核对、DeepSeek 无 index/id 单调用多片续传不拆分与 index 交错分离、WebFetch 安全 DNS 包装器拦截回环并放行公网 IP 等 seam 测试在 GREEN 轨验证。
  - 设备侧 GREEN（`--expect-pass`）：**2 类全过、9 项通过**（目录 `phaseB-r6-w2-green`）。
  - JVM 侧 GREEN（`--expect-pass`）：**15 类 130 项通过**。
  - GREEN 说明：phaseB-r6-w2-green 带 --expect-pass 一次通过：JVM 15 类 130 项（3 个新类 13 项 + 12 个既有回归类 117 项，含 DeepSeekApiTest 38、AgentLoopV3Test 11、UsageIntegrityTest 10 等）与设备 2 类 9 项全部 ok=True。在最终 W2 生产代码上首轮即全绿（firstPassAllGreenOnFinalCode=True）。
- **W3（BUG-7 / BUG-8 / BUG-15 / BUG-16 与死循环/Hook）**（提交 `16fa68e618bcfa4897d9729c16adb63cf7853395`）：
  - 设备侧 RED（生产源码未改，目录 `phaseB-r6-w3-red2 + phaseB-r6-w3-red4`）：**2/2 项断言失败**。
  - JVM 侧 RED：**6/6 项失败**。
  - RED 说明：未改生产代码上 RED 业务断言：JVM phaseB-r6-w3-red2 类 AgW3AgentLoopAndDiffRedJvmTest 4/4 干净 AssertionError（死循环同参同错与双工具交替错误均跑满 maxSteps 返回 MAX_STEPS 而非 TOOL_ERROR expected TOOL_ERROR was MAX_STEPS；大折叠 diff 头部总 added=160 被 parse 忽略重算可见数 expected 160 was 0；正文含行尾标记子串导致 parse 只剩 [alpha, ] 丢掉 gamma-changed）。设备 phaseB-r6-w3-red4：bug8 超时杀 shell 后 0.8 秒内心跳文件继续增长 size 52→78（AssertionError）；BUG-15 用基准实测在 JDK 25 与 Android ICU 都卡死的 ^(?:.*a){30}$（60 个 a+b），JVM phaseB-r6-w3-red4 2/2 AssertionError（1.5s 超时）与设备 bug15 同样 AssertionError（1.5s 超时，0 崩溃）。合并后 RED 轨 JVM 2 类 6/6 业务断言失败 + 设备 1 类 2/2 业务断言失败 = 8/8。
  - RED 说明：如实记录 RED 测试源迭代过程：r6-w3-red 首轮因测试漏 import diffTextLines 编译未执行（tests=0）且终端命令里 `# tag` 注释吞掉同行 `sleep 30` 使 shell 立即 exit=0（测试夹具自身断言 exit 含 timeout 失败）；r6-w3-red2 只修这两处测试源后 JVM 4/4 与设备 bug8 干净 RED。r6-w3-red3 用常见 `(a+)+$` 实测在 JDK 25（自动占有优化）与 Android ICU 上均未卡死而基线通过（未冒充 RED，日志保留在 phaseB-r6-w3-red3），经 Java 基准脚本实测改选真正抗优化的 `^(?:.*a){28..30}$` 后在 r6-w3-red4 拿到双端真实超时 RED。BUG-7 启动顺序因需新增内部就绪信号接口，在 GREEN seam 测试验证顺序与首值就绪，未伪造为未改代码上的断言 RED。
  - seam/新增接口测试轨说明：AgentHook 为本次新增扩展接口（旧代码无此类无法在未改代码编译），其 beforeTool 否决零执行、afterTool 输出落盘首尾摘要与 toolTruncated、onStop 回调、ToolDoomLoopDetector 成功重置不误报、正则守卫正反例与取消传播、BUG-7 awaitStartupRecoveryForTest 就绪后自定义 profile/demo 已加载、终端取消路径杀后台循环，均在 GREEN seam 轨验证并在此声明。
  - 设备侧 GREEN（`--expect-pass`）：**7 类全过、37 项通过**（目录 `phaseB-r6-w3-green-final`）。
  - JVM 侧 GREEN（`--expect-pass`）：**9 类 62 项通过**。
  - GREEN 说明：统一 GREEN 目录 phaseB-r6-w3-green-final 在完全相同的最终 W3 src/main 树上一次 --expect-pass 全过：JVM 9 类 62 项 + 设备 7 类 37 项 = 16 类 99 项全部 ok=True（含 V8BossAcceptanceInstrumentedTest 12 项子代理白名单验收、SubagentAndPrewarmInstrumentedTest、HarnessAndQueueBugfixInstrumentedTest 9 项、设置 UI 与宿主终端回归全过）。
  - GREEN 说明：中间轮次失败如实记录（因此 firstPassAllGreenOnFinalCode=False）：green 编译未过（补丁脚本重复插入 doomLoop 声明、正则 \d 转义与 ensureActive import）；green2 JVM 62 项全过但 isolated assemble 因测试缺 import AppContainer 未过；green3 设备回归类全过但终端两个子进程测试仍败——根因是 Android 36 进程实现为 java.lang.UNIXProcess，没有公开 pid() 方法且 p.javaClass 字段访问需遍历私有字段 pid（经 logcat 诊断确认 rootPid 取得后子进程 [2368,2369,2461] 全部成功清除），修正并去除临时日志后统一重跑 r6-w3-green-final 全绿。
- **W4（BUG-14 / BUG-17 / BUG-18 / BUG-19 / BUG-20 / BUG-21 与 INAPP-2）**（提交 `c59bcc453150a380ccdaaa29637deb34daae8f04`）：
  - 设备侧 RED（生产源码未改，目录 `phaseB-r6-w4-red2`）：**5/5 项断言失败**。
  - RED 说明：未改生产代码上一轮 phaseB-r6-w4-red2 即拿到设备 1 类 5/5 全部干净业务 AssertionError 失败（crashed=False，0 进程崩溃）：BUG-14 旧快照含不可写子目录时旧目录删除失败降级合并拷贝导致旧文件 locked/stale-locked.txt 残留混入新快照；BUG-19 无 host 的 https:// 未拦截甚至真的返回「已打开 https://」、笔记符号链接照样读出目标 17 字节内容、2 MiB 超大笔记直接全量读入返回长度 2097152；BUG-21 30 列表格单元格 StaticLayout 宽度被下限强制为 20px 超出列宽 colW=16px。
  - RED 说明：首轮 r6-w4-red 仅因测试引入项目未依赖的 androidx.test.uiautomator.UiDevice 编译失败（tests=0 未执行，生产代码未改）；改为标准 ACTION_HOME Intent 后未改生产代码跑出上述 5/5 业务断言 RED。
  - RED 说明：BUG-17（空目录 delete 返回值防御性检查与 Locale.US 格式化）、BUG-18（Compose remember 补 engine 键）、BUG-20（取消重抛与 loadModels 服务商切换竞态）因不易在未改代码上构造稳定非时序业务 RED 或涉及内部状态，按 GREEN seam/既有回归测试验证并在本说明中明示，未伪造为断言 RED。
  - seam/新增接口测试轨说明：工作区已有空目录恢复正常 happy path 与正常笔记读取、DeviceBridge.openApp 大写 HTTPS 前缀链接分支（launcher seam 零外跳验证）、正常表格/公式 PDF 导出、以及 BUG-17/18/20 对应的 WorkspaceBackupEngineReviewJvmTest、LatexAlignmentTest、V861UiAndSecurityInstrumentedTest、TrialV71SafetyInstrumentedTest 等回归在 GREEN 轨全量通过。
  - 设备侧 GREEN（`--expect-pass`）：**8 类全过、41 项通过**（目录 `phaseB-r6-w4-green + phaseB-r6-w4-green2`）。
  - JVM 侧 GREEN（`--expect-pass`）：**1 类 5 项通过**。
  - GREEN 说明：生产修复一次到位全部测试通过：设备 8 个类（phaseB-r6-w4-green2）与 JVM 1 个类（phaseB-r6-w4-green）全部 ok=True（src/main 在两轮间零改动，仅 seam 测试源码中 Markdown 公式字符串 `$x^2$` 未转义触发 Kotlin 插值导致首轮 isolated assemble 编译未执行，改测试字符串为 \$ 转义后设备全部通过；因此 firstPassAllGreenOnFinalCode 如实记 False）。
  - GREEN 说明：合并证据为 JVM 1 类 5 项 + 设备 8 类 41 项 = 9 类 46 项全部通过，同时覆盖 8 个既有回归类（DeviceBridge 6、LatexAlignment 3、V861ReviewFixes 5、DocumentEngine 3、TrialV71Safety 14、V861UiAndSecurity 2、WorkspaceBackupEngineReviewJvm 5 等）。

**未照搬项与边界原因对照表**：

| 条目 | 未改原因与替代处理 |
| --- | --- |
| BUG-12（`exportSchema`/`AppDatabase.kt` 与 `MIGRATION_10_11` 批大小） | 按用户确认边界保留 `AppDatabase.kt` 与 `app/schemas` 相对基线零 diff；迁移 10→11 为一次性升级路径，本轮不动以避免破坏 Room v11 零差异承诺。 |
| INAPP-2（开 R8 / 改 release 签名兜底） | 仅修正 `ci/android-ci.yml` 误导 R8 的文案；不启用 R8、不改签名配置以保住 `app/build.gradle.kts` 零 diff 和原证书覆盖升级兼容。 |
| INAPP-3（CI 放 `.github/workflows/`） | 推送凭据无 `workflow` scope，GitHub 会拒绝 workflow 路径 tree 写入；保留 `ci/android-ci.yml` 并在说明中写清手动启用方式。 |
| INAPP-4 / INAPP-5（品牌名、键名、封面姓名院系） | `DALЁKO`（西里尔 `Ё`）为既定双关品牌名予以保留；`daleko_secrets`/`KEY_ALIAS` 保持不变保护已存凭据；报告封面姓名与院系为课程评分标准明确要求；本地路径文件仅存本机不提交 git。 |
| ARCH-1 大文件拆分、只读工具并行执行 | 拆 2000 行级 ViewModel 与并行执行共享状态风险高、偏离本轮修复边界；`AgentEngine` 保留串行确定性以便严格维护 `tool_calls` 配对、审批顺序与 Steer 插话语义。 |
| Section 6 子代理放开检索白名单 | 不扩 `CHILD_TOOL_NAMES`：`V8BossAcceptanceInstrumentedTest` 明确断言子代理白名单不因功能迭代扩张，`ExecutionPolicy` 子代理工具集亦同步依赖该最小权限边界。 |
| Section 6 断点按步恢复 / 父子 Span 表列 / MCP 运行时 / Prompt Caching 显式断点 | 跨进程按步恢复与父子 Span 字段涉及新表列或复杂状态机；MCP 属于后续扩展专项；DeepSeek 服务端自动上下文缓存已自动生效，Anthropic `cache_control` 未改以免破坏现有 system 字符串契约。 |
| 第 7、8 节（扩展中心离线技能商店 / 插件工坊） | 两份章节均明标「设计建议，尚未实施」，属于用户指定排在本次修复交付之后再实施的插件市场新功能，故不混入本轮修复冻结。 |

**审查文档动态跟踪记录**：应本人要求，本轮在开发中持续监控外部审查文件 `debug_antigravity.md` 的 SHA-256 变化并保存逐版快照与 diff。开发期间观察到的版本演进为：v1（34537 字节）、v2（46518 字节）、v3（64962 字节）、v4（89498 字节）。冻结前最后一次观察到的文件字节数为 **89498**、SHA-256 为 `84487c5dc679bbbda0fd371ffda7fe0d63c4660401735638ff880b667bfc489d`。其中第 6 节（Harness 分析）中符合边界的项已在 W2/W3 落地；第 7、8 节插件市场/工坊设计按既定顺序放到本交付之后单独实施。
  - 核验说明：上述冻结前最后观察哈希与已完成动态纳入修复的版本一致（v4，第 1–8 节结构完整），冻结前经脚本复核未再出现新的 BUG 条目变更。
- **本轮干净构建首轮 Lint 拦截与闭环（如实记录，未进入仪器阶段）**：第一轮对代码提交 `c59bcc453150a380ccdaaa29637deb34daae8f04` 执行干净 `git archive --no-build-cache` 构建时 `:app:testDebugUnitTest` 通过，但 `:app:lintDebug` 检出 `FileSearchTools.kt` 中 `ArrayList.removeLast()` 绑定 Java 21 `SequencedCollection.removeLast()` 需 API 35（项目 minSdk 26）而报 `NewApi` Error，构建在 Lint 阶段中止、未进入隔离仪器全量阶段（原始日志见 `clean-archive-862b-build.log` 与本地记录 `review6-full-run-round1.json`）。修复为改用 API 1 即有的 `removeAt(stack.size - 1)`（本地增量 Lint 0 Error 已预验证），闭环提交为 `37638ad574ee51a7cfc8b14951cefee7aba5a7e1`；本表与第五节全部数字均取自最终代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 上重新从头执行的完整干净构建与全新目录全量隔离测试，未沿用任何首轮部分结果。

- **本轮最终代码干净全量结果**：本轮 117 类全量首轮一次通过 **116/117** 类（首轮方法通过 526/527），首轮未一次通过类经独立 `pm clear` 复跑通过 0/1 类，最终覆盖 116/117 类（首轮与复跑严格分开记录，未写成首轮全过）。声明夹具方法替代口径透明说明：严格整类口径最终覆盖 116/117 类（原始 summary.json 字段未改写）；R7WaveMRedTest 仅方法 n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal 在首轮 9/10、复跑 9/10 均失败（夹具给非演示 OPENAI_COMPAT 服务商配置了 text/plain 文档附件，触发产品既有门禁（非演示且非 DeepSeek 服务商仅允许图片附件）拒绝；非 DeepSeek 非演示文档不可发属既定产品规则，不削弱生产门禁；该类 firstPassAllGreenOnFinalCode=false 与原始严格统计如实保留、锁定测试文件未改，该类其余 9 项全部通过）；同轮全量内对修正夹具后的等价验证类 R7WaveMReviewParityTest 另以全新 `pm clear` 独立进程运行实测 2/2 通过。按预先声明且经脚本逐项核验（目标类首轮与复跑均只失败该单一方法、无崩溃/超时/abort、替代验证类全过）的替代规则，有效覆盖为 117/117 类。

---

## 迁入详录｜外部第六轮深度代码审查 N71–N84 与 T31–T60 修复记录（Wave L / M / N / O / P / R8 + EXT 分支同步修复，TDD 先红后绿与干净全量闭环）

- **审查来源与选定范围**：外部审查者对 GitHub `main` 的 `8f27c8eb4ebd3f54fc94cb53bdd594e1a0588aa6`（业务代码 `37638ad`）出具《DALYOKO 第六轮深度代码审查》（N71–N84 共 14 项、T31–T60 测试清单与若干架构建议）。本人拍板 **在 `main` 分支全修 14 项 N71–N84，并纳入 T45（`ComposerTrackedStateFlow` 的 `staged.update`/CAS revision）与 T46（持久任务创建防重复点击）、文档校准（T20 语义统一、N70 复杂度口径、§十三.D 绝对化措辞改为故障注入条件范围口径）、T60（`AgentApprovalUiInstrumentedTest` 偶发根因定位与连续独立运行）**，修完后重新干净 `git archive --no-build-cache` 全量验收、冻结新 `FINAL_SHA`（取代第六轮前冻结的 `8f27c8eb`）、刷新桌面原签名 Release APK（只放桌面、不装机、不发 GitHub Release、沿用原证书）与课程 PDF/DOCX/MD（新封面并新增案例 10（第六轮）与案例 11（R8/EXT 追加复核），另在第 7 节扩展中心独立分支同步 main 修复并修 EXT 项后单独刷新桌面独立试用包（不并入本评阅 main），评阅提交以本冻结版本为准）。按拍板排除的大项原因见本节末条。
- **分支与扩展中心边界**：feature/skill-marketplace 扩展中心分支已 merge 本轮 main 干净代码提交 ef754cb95faa 并修复 EXT 项（最终提交 72f342cc85f5 已推送远端核验），保持独立分支单独交付、单独桌面试用包，不合并进本次课程评阅 main。
- **六个 `main` 侧 TDD 波次提交（均已推送并脚本核验为干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c` 的祖先）**：
  - Wave L（N71–N73 迁移 PREPARED 原文件保护、队列 SQL-only CAS 准入/终态保护与手动差异确认，T31–T38 及 T60）：`7074b187899cf05e00aba955db0175b875ac496c`；
  - Wave M（N74/N76–N78 与 T45/T46 输入框 revision、失败草稿生命周期/ABA、打断发送一致性、复核一致性与持久任务防连击）：`0a3a9477991487297d2bfc9223a4145852fb20b3`；
  - Wave N（N75/N79–N83 普通队列检查点附件、固定空根重绑、Schema 校验/流式匿名槽位/`toolIsError` 持久化与回放/全类别死循环检测，T47–T54/T58）：`fead9603e3ebaa52b43a6ca400005b8f4ef9e12a`；
  - Wave O（N84 试做跨存储日志化恢复、T59 千文件基准与 T20 注释对齐，T55–T57/T59）：`0585048ed74b7a5c5bd93eb2bdd3c5993b271aa3`；
  - Wave P（干净全量回归捕获的入队分支叶假暂停竞态修复与 c01 队列链闭环）：`c1976babde4dad45cb14984cc19a5ed2758f0959`；
  - Wave R8（追加外部复核 R8-BUG-1..4 与 LOW 1–8 安全/资源/准确性加固）：`ef754cb95faa3d2e66bc24ef7871880a03c2b95c`（即本轮干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c`）。
- **Room v11 与零依赖硬约束（脚本自动断言通过）**：6 个 `@Entity`/`@Database` 定义文件、`app/build.gradle.kts` 与 `app/schemas` 相对基线 `5b4627d` **零差异**（`DALYOKO_DATABASE_VERSION = 11`、`exportSchema = false`、表/列/索引与 `identityHash` 不变），零新增第三方 Gradle 依赖，release 签名配置与凭据存储键名 `daleko_secrets`/`KEY_ALIAS`、西里尔 `Ё` 品牌名与封面姓名院系均未改。本轮所有 DAO 改动（队列 CAS 条件 `UPDATE` 与 `TOOL_RESULT_META` 查询）均为 SQL-only `@Query` 方法，不进 Room schema；`TOOL_RESULT_META` 利用既有 `run_steps` 表存储版本化 JSON（`v=1`，按 `messageId`/`runId`/`toolCallId` 精确关联），不新增消息列。全程只对隔离包 `com.example.dalyoko.validation` 测试与 `pm clear`，未调用真实付费模型 API，未读取用户私密 token。11 份核心 RED 测试文件在冻结前已由脚本重新计算 SHA-256 并断言与正式 RED 记录逐字节一致。
- **Wave L（N71–N73 迁移恢复、队列状态机与手动复核差异确认，T31–T38 + T60）**（提交 `7074b187899cf05e00aba955db0175b875ac496c`）：
  - 设备侧 RED（仅含默认 `null` 空钩子的行为不变准备补丁，目录 `r7-wl-red-clean`）：10 项中 **9 项失败**（全部 AssertionError/ComparisonFailure，`assertionOnly=True`、`crashed=False`，T32 不同内容基线对照通过）；仪器端正式 RED 文件 SHA-256 与 GREEN 逐字节一致（`136b94b4e1c304b4a5e5df226fb5603f78eca3fd801fa0e02e4b5987b8e769c6`）。
  - 设备侧 GREEN：目录 `r7-wl-green1` **10/10 通过**（首轮一次通过）；后置差异确认新接口接缝测试 `R7WaveLConfirmSeamTest` 6/6 首轮通过（如实标注为接缝测试，不冒充 TDD RED）。
  - 定向回归：10 个相关既有类 10/10 全过（60 项，首轮全过，目录 r7-wl-regress1）。；T60 根因为夹具在 tearDown 新建 AppContainer 共享内存库后立即 db.close() 撞后台事务 endTransaction；改为单实例、等启动恢复、先卸载组合并 cancelAndJoin appScope 再关库；修后连续 30/30 次独立进程运行全过（summary passed=30/30）。
- **Wave M（N74/N76/N77/N78 草稿生命周期与输入框一致性 + T45/T46，T39–T46）**（提交 `0a3a9477991487297d2bfc9223a4145852fb20b3`）：
  - JVM RED/GREEN：目录 `r7-wm-red-jvm` **3/3 项 AssertionError 失败** → `r7-wm-green-jvm` **3/3 通过**（RED 还实证出 `tryEmit` 同样绕过代理漏增 revision，已一并修复；测试 SHA-256 字节一致）。
  - 仪器端主测试类 RED：目录 `r7-wm-red-inst` **10/10 项全部干净 AssertionError/ComparisonFailure 失败**（`assertionOnly=True`、`crashed=False`），测试文件 SHA-256 RED/GREEN 字节一致。
  - 如实披露夹具问题（不篡改锁定测试文件）：n78b fixture used text/plain on non-demo OPENAI_COMPAT which product TaskCoordinator.kt:273 intentionally rejects (only images allowed for non-DeepSeek non-demo). Kept byte-identical; corrected equivalent tests live in R7WaveMReviewParityTest (2/2 green). 该 9 项有效测试随后逐方法独立隔离运行 **9/9 全过**（且整类运行亦只失败该方法），`firstPassAllGreenOnFinalCode` 对该类记为 `false`。修正夹具后的等价复核一致性测试 `R7WaveMReviewParityTest`（真实 PNG 图片附件）在 `7074b18` 未修源码上取得干净 RED（`r7-wm-parity-red-official` 2/2 AssertionError）并在 GREEN 首轮 **2/2 通过**，测试文件 SHA-256 字节一致。
  - 当波全量 JVM 与回归：73 类 359 项 JVM 全过；15 个相关设备回归类 15/15 全过（82 项，首轮全过）。Wave M 过程出现 1 次缺 kotlinx.coroutines.cancel 导入编译失败（未执行测试）与 R7WaveMReviewParityTest 早期夹具的纯编译/夹具配置异常（未进入有效 RED 目标断言）均未计入 RED；正式 RED 目录分别为 r7-wm-red-jvm、r7-wm-red-inst、r7-wm-parity-red-official。
- **Wave N（N75/N79–N83 队列检查点附件、固定空根重绑、工具 Schema/匿名流式槽位/工具错误元数据/死循环，T47–T54/T58）**（提交 `fead9603e3ebaa52b43a6ca400005b8f4ef9e12a`）：
  - JVM RED/GREEN（零新钩子，纯现有 API）：`r7-wn-red-jvm-final` **9/11 项 AssertionError 失败**（T52 单调用续传与 T58 基准正对照通过）→ GREEN **11/11 通过**，测试 SHA-256 字节一致；最终代码全量 JVM 复验 **74 类 370 项 0 失败 0 错误**。
  - 仪器端 RED/GREEN（零新钩子，走真实 `vm.enqueueDraft()` 自动续发后最终 `ModelRequest` 的附件 `file_id` 块）：`r7-wn-red-inst-official` **5/6 项目标断言失败**（显式空检查点对照通过）→ `r7-wn-green-inst2` 与最终代码复跑 **6/6 通过**，测试 SHA-256 字节一致；另 21 个相关设备回归类 **21/21 全过（127 项，全部首轮通过）**。
  - T58 实测指标（2928 匿名片段 / 120011 字符，非严格微基准、含 JVM 波动）：锁定 SHA 正式 RED `377.73 ms`、堆增量约 `42.13 MiB` → 正式 GREEN `55.15 ms`、堆增量约 `13.14 MiB`（其余复跑耗时约 25–58 ms）。根因为旧热路径对每个匿名续片都先 `lastAcc.isCompleteJsonObject()` 全量解析增长中的字符串、后判参数头是否以左花括号开头（`O(n²)` 扫描）；现改为 O(1) 增量括号/字符串/转义状态并先判参数头左花括号前缀。
  - 过程修正如实记录：T52 初版含第 4 片会在旧逻辑末尾拼成非法 JSON 导致未执行而通过 RED，按审查原文最小边界（第 3 片后停止、B 恰为合法但串接的 'B-tail-A'）改为 3 片后重新取得干净 RED；T47–T48 初版测试手动重复调 drainer.drain 与 VM 自动 triggerDrain 撞车（夹具时序断言失败，未冒充目标 RED），改为直接验证自动续发后第 2 轮最终 ModelRequest 的附件 ID。相关编译失败迭代（未执行测试）均不计入 RED。
- **Wave O（N84 试做跨存储目录与增量一致性 + T59 千文件基准 + 文档与注释校准，T55–T57/T59）**（提交 `0585048ed74b7a5c5bd93eb2bdd3c5993b271aa3`）：
  - 设备侧 RED（仅含默认 `null` 空钩子补丁，目录 `r7-wo-red-inst`）：4 项中 **3 项失败**（T55 `ComparisonFailure` DB=V2/文件=V1 混搭、T56 恢复后正式目录仍缺失只剩孤儿目录、T57 新 V2 落位后 `.bak` 残留未清；`n84` 提交前失败对照通过，`assertionOnly=True`），测试 SHA-256 与 GREEN 字节一致（`8ae88f9a7e188de90a854d733375f778da94b2f7735757c9415219f3b00a8bdb`）。
  - 设备侧 GREEN：`R7WaveOTrialSnapshotRedTest` **4/4 首轮一次通过**，`R7WaveOT59RollbackBenchmarkTest` 与 `AgW4DeviceRedTest`（反射直调 `persistBranchSnapshotFiles`）同轮全过。最终代码 19 类试做/回滚定向回归 **19/19 全过（114 项，首轮全过）**。
  - 中间回归发现与闭环（如实记录）：定向回归首轮捕获既有 V7AcceptanceInstrumentedTest 在随机 UUID 目录 provider 夹具下 NPE：N84 新流程多次调用 branchFilesRoot() 得到不同目录导致回滚掉新 DB 行；修复为 TrialManager 实例内 by lazy 缓存一次根目录后，19 类 114 项全量定向回归从头重跑 19/19 首轮全过（不在定向旧结果上冒充）。 T60 已在 Wave L 完成根因修复与 30/30 独立复跑，本波次不重复改测试。
- **Wave P（干净全量回归捕获的队列链头假暂停竞态修复与 c01 闭环）**（提交 `c1976babde4dad45cb14984cc19a5ed2758f0959`）：
  - 干净全量首轮暴露与未强行冻结披露：Wave O 代码提交 0585048 的首次干净全量（原目录 full-instrumented-r7-final 原样留档、结果 JSON 另备份）中：干净归档 --no-build-cache 构建、JVM 74 套件 370 项 0 失败与 Lint 0 Error 均通过；隔离仪器 114 类首轮严格整类通过 112 类、首轮方法 516/518 项通过，严格整类最终覆盖 112/114 类。两个未覆盖类中：① V85ReliabilityAndBackupInstrumentedTest.c01 在首轮与复跑均以 TimeoutCancellationException（25 s）失败，定位为 enqueueDraft 将运行任务自身消息落库导致的 currentLeafId 前推误判为“分支位置已变化”而把队首 B 置为 PAUSED 的潜伏竞态（此前各波定向回归未选中该长场景，单独复现 3/3 卡住）；② R7WaveMRedTest 仅 n78b 夹具方法按既定产品门禁失败（Wave M 起已披露的夹具缺陷）。本人未在 0585048 上强行冻结，而是先按 TDD 修复该真实竞态并推送 Wave P 提交，再对 Wave P 从头重跑干净无缓存全量（目录 full-instrumented-r7-final2）。
  - 确定性 TDD RED（生产侧仅默认 `null` 空钩子 2 行，目录 `r7-wavep-red-clean`）：2 项中 **1 项目标断言失败**（`org.junit.ComparisonFailure`：运行中任务自身完成推进 currentLeafId 不得把排队项误判为“分支位置已变化”而暂停（否则阻塞整个队列链） expected:<[QUEU]ED> but was:<[PAUS]ED>；手动切分支正对照 `enqueueDuringRealManualBranchSwitchStillPausesItemPositiveControl` 通过；`crashed=False`、`timedOut=False`）。测试 SHA-256 与 GREEN 字节一致（`7de9dc63aa114fb2b249d7a313abf2a019b699e3cf23ef29fd4dc493626a943d`）。
  - GREEN（目录 `r7-wavep-green1`）：`R7EnqueueBranchRaceRedTest` **2/2 首轮通过**，`V85ReliabilityAndBackupInstrumentedTest` 整类 **10/10 首轮通过**（含原失败 `c01`）。
  - 强化压测与回归：原 `c01` 在修复代码上连续 **20/20 次独立进程**全过、新竞态测试类连续 **10/10 次独立进程**（每次 2 项）全过；16 个队列/切分支/上下文压缩相关回归类 **16/16 首轮全过（93 项）**；`R7WaveMRedTest` 在最终代码整类仍仅 `n78b` 失败、其余 9 项逐方法独立运行 **9/9 全过**；全量 JVM **74 套件 370 项 0 失败 0 错误**。
  - 修复机制：新增 `branchSwitchSeq` 单调计数（仅在 4 处显式分支切换入口——`select`、上下文压缩写新分支、编辑器检查点写新分支、`jumpToSourceMessage`——以奇偶序保护前后包裹递增），`enqueueDraft` 比较稳定计数而非裸 `currentLeafId`（`branchSeqAfter != before.branchSeq`），使运行中任务自身的用户/助手消息落库不再误判为手动切分支，同时保留真实手动切分支暂停保护。
  - 过程记录：测试首次准备有 1 次纯编译失败（钩子位于 ui.chat 包而测试位于 harness 包漏 import，未执行测试，不计入 RED）；正式 RED 生产侧仅默认 null 空钩子 2 行新增。run_targeted_r7.py 的 assertionOnly 正则以方法括号后空格分隔为假设，AndroidJUnit 输出 1) method(fqcn) 紧接换行使其误标 False；已按原始日志逐行解析核验唯一异常类型为 org.junit.ComparisonFailure（AssertionError 子类）并另存 verified-red-summary.json，原始日志未改。
- **Wave R8（第六轮后外部追加复核：R8-BUG-1..4 与 LOW 1–8 安全/资源/准确性加固）**（提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c`）：
  - 审查来源与范围：外部复核者确认前序 BUG 项修复有效后提出 R8-BUG-1..4（终端进程树/外部 kill 泄漏与无条件 sleep、ReDoS 预检重复与漏判误判、Docx DTD 扫描 CDATA 误判与 UTF-32 绕过及内存放大、试做目录删除软链与权限问题）与 8 项 LOW 打磨、2 处报告错字。本人拍板在 `main` 全修 R8-BUG-1..4 与 LOW 1–8 并修正报告模板错字。
  - 纯 JVM TDD（锁定测试文件 `R8HardeningJvmRedTest.kt`）：正式 RED 目录 `r8-jvm-red-locked` 7 项中 **6 项 AssertionError 失败**、0 error（溢出截断正对照通过，`assertionOnly=True`）→ GREEN `r8-jvm-green1` **7/7 首轮通过**；SHA-256 RED/GREEN 字节一致（`6a8b9321eeb1741a7307251e0d1c67b41b8eaad5558033924c945659fdcb4287`）。
  - 设备端 TDD（锁定测试文件 `R8DeviceHardeningRedTest.kt`）：正式 RED 目录 `r8-inst-red1` 6 项中 **5 项失败**（`assertionOnly=True`、`crashed=False`、`timedOut=False`，ApiKeyStore 瞬时异常正对照通过）→ GREEN `r8-inst-green1` **6/6 首轮通过**；SHA-256 RED/GREEN 字节一致（`bbf471d5823e4c1964e8db0f3a09a947969a9b02d8072a00944e4664b3dd6e33`）。
  - 定向回归与全量 JVM：JVM 回归批 5 类 37 项全过（含 `-Xmx64m`/`-Xmx96m` 子进程 Zip 炸弹内存上限测试）；设备回归第一批 10 类 51 项、第二批含密钥/诊断类 6 类全部首轮通过；最终代码全量 JVM **76 套件 379 项 0 失败 0 错误**。另写明确标注为非 RED 的后置补充验证测试 `R8LowSanitizerPostSeamJvmTest` 与 `R8LowPostSeamInstrumentedTest` 覆盖脱敏细项与导出目录占用失败分支。
  - 中间回归缺陷与闭环（如实披露）：第一轮 GREEN 中间回归 r8-jvm-reg1 捕获我初版 readZipEntryLimited 改用 ByteArrayOutputStream 倍增扩容在 -Xmx96m 模板 Zip 炸弹子 JVM 中超限检查前膨胀到 64MB 导致 OOM（AgW1DocAndSanitizerRedJvmTest 1 项失败）；立即改为 64KB 定页直读累积（每页严格按 maxBytes 剩余额度封顶）+ 达上限 1 字节探测即抛 IllegalArgumentException（累积峰值严格 ≤ maxBytes、炸弹路径零二次结果拷贝），随后 JVM 5 类与设备批从头重跑全部首轮全过（r8-jvm-reg2 5 类 38 项、r8-inst-green1 10 类 51 项、r8-inst-reg2 6 类全部通过）。本项中间回归缺陷与闭环如实披露，未计入 RED。
  - 过程准备与夹具修正记录：RED 前准备补丁仅在 TerminalTool 加默认关闭的外部 kill 工厂/活性判断参数与两个 AtomicInteger 计数器、在 ApiKeyStore 加默认 null 的 prefs/keyForLoad 测试接缝（生产默认路径与基线行为一致）。纯编译未计入 RED 的迭代：JVM 测试 cdataXml 字符串拼接 .toByteArray 优先级括号漏加（1 次）；spill 测试夹具构造非法工具名 '../evil
ame' 被 ToolSpec 既有正则拒绝抛 IllegalArgumentException（夹具在进 SUT 前失败，修正为合法工具名后重跑正式 RED）；spill 断言预期数笔误 4 写成 5（锁 SHA 前修正后重跑正式锁定 RED r8-jvm-red-locked）；后置非 RED 测试 R8LowPostSeamInstrumentedTest 字段名 message 改为 reason（纯编译失败，属后置测试非 RED）。另有两项纯行为清理无独立 RED：DeepSeekApi 冗余 .also 去除（由 R7WaveNProtocolRedJvmTest 与全量 JVM 覆盖）与 mkdirs 结果检查（导出临时目录失败分支由后置测试 R8LowPostSeamInstrumentedTest 覆盖、迁移路径由迁移回归类覆盖）。报告模板中 Myer→Myers、超时→超时的两处错字已在报告生成脚本 build_report_final.py 直接修正，README 原文已是 Myers 无该错字。
  - LOW 1–8 逐项处理与验证：L1：AgentHook.truncatesToolOutput 默认 false，ToolOutputSpillHook 覆写 true；AgentEngine 仅在真实截断/溢出钩子替换时标 toolTruncated=true；同时消除 doomHaltReason!!（局部不可变 haltReason 智能转换）；L2：ToolOutputSpillHook 文件名加入 call.id SHA-256 前 4 字节 hex + 实例随机 6 hex + 自增序号，safeToken 过滤 spec.name 与 call.id；L3：ApiKeyStore.load 改 catch (e: Exception)，保留 InterruptedException 中断恢复与 KeyLoadFailureKind 分类，Error 不再吞掉；L4：DiagnosticSanitizer 支持 C:/ 与 C:\ 单层路径、行尾未闭合引号 Authorization/x-api-key 脱敏、单引号保持单引号占位且 URL 不被误切；L5：ChatQueueDrainer.computeManualEnvironmentDiffs 对 sha256Hex 返回 null（读取异常）显示“读取失败，无法核对内容”而非“内容已修改”，仍 fail-closed；L6：DeepSeekApi 删除 slotKeyByIndex/slotKeyById getOrPut 后冗余 .also 回写；L7：build_report_final.py 模板两处 Myer/超时改为 Myers/超时（冻结后重新生成 PDF/DOCX/MD 生效）；L8：ChatBackupExportService 导出临时目录 mkdir 结果检查返回 ok=false；FullMigrationEngine 4 处目录创建结果检查。
- **本轮最终代码干净全量结果**：干净验证代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c`（`app/` Git tree `49569a002682d029254fd75579ce5884d603e381`，与最终 README 冻结提交 `app/` 树逐字节一致，冻结提交仅改 `README.md` 与 `docs/reports/RELEASE-8.6.2-verification.md`）；`git archive` 独立短路径目录 `--no-build-cache` 构建（`testDebugUnitTest` + `assembleDebug` + `assembleRelease` + `lintDebug`）Gradle 退出码 `0`、JVM 共 `379` 项 0 失败 0 错误、Lint `0 Error / 33 Warning`；隔离包全量仪器测试：本轮 117 个测试类首轮一次通过 **116/117** 类（首轮执行 527 项、通过 526 项），首轮未一次通过类 1 个经独立 `pm clear` 复跑通过 0 个，最终覆盖 116/117 类（首轮与复跑严格分开记录，未把复跑写成首轮全过）。声明夹具方法替代口径透明说明：严格整类口径最终覆盖 116/117 类（原始 summary.json 字段未改写）；R7WaveMRedTest 仅方法 n78b_nonDemoInterruptHighRiskReviewMatchesPrepareAndConfirmStopsOriginal 在首轮 9/10、复跑 9/10 均失败（夹具给非演示 OPENAI_COMPAT 服务商配置了 text/plain 文档附件，触发产品既有门禁（非演示且非 DeepSeek 服务商仅允许图片附件）拒绝；非 DeepSeek 非演示文档不可发属既定产品规则，不削弱生产门禁；该类 firstPassAllGreenOnFinalCode=false 与原始严格统计如实保留、锁定测试文件未改，该类其余 9 项全部通过）；同轮全量内对修正夹具后的等价验证类 R7WaveMReviewParityTest 另以全新 `pm clear` 独立进程运行实测 2/2 通过。按预先声明且经脚本逐项核验（目标类首轮与复跑均只失败该单一方法、无崩溃/超时/abort、替代验证类全过）的替代规则，有效覆盖为 117/117 类。

**T31–T60 测试清单覆盖对照表（脚本已逐行断言所引测试方法在源码中真实存在）**：

| 编号 | 审查清单用例 | 对应测试类与方法 | 实测覆盖要点 |
| :--- | :--- | :--- | :--- |
| T31 | PREPARED 中断原目录同名同哈希文件保留 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t31_preparedPowerLossOriginalSameHashFileMustSurvive`） | PREPARED 标记写入后模拟断电，同名同哈希原文件未删且哈希一致保留 |
| T32 | PREPARED 中断同名不同内容文件保留 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t32_preparedPowerLossDifferentContentFileMustSurvive`） | 同名不同内容原文件保留（同时在 RED 基线通过，作正对照） |
| T33 | 移动工作区前抛 IOException 原目录不变 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t33_preparedIOExceptionBeforeMoveMustNotDeleteOriginalSameHashFile`） | 移动前 I/O 异常不触发按迁移包哈希删原文件回滚 |
| T34 | 自动准入期间用户取消 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t34_cancelDuringAutoAdmitValidationMustNotEnterAdmittedOrStartModel`） | 校验后提交前挂起取消：快照保持 CANCELLED、模型请求 0 次、不入队 |
| T35 | 校验期间清空全部队列 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t35_clearAllQueueDuringAutoAdmitMustNotStartAnyDeletedTask`） | 两条队列在准入校验期被清空：两条均保持 CANCELLED、模型请求 0 次 |
| T36 | 用户删除后发生提交前失败 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t36_preCommitFailureAfterUserRemoveMustNotReinsertDeletedQueueRow`） | 已删除队列行不被提交前失败回调重新插入，状态保持 CANCELLED |
| T37 | 手动发送前同 Profile 修改 endpoint | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t37_manualResendWithChangedEndpointMustRequireDiffConfirmBeforeOverwritingOrSending`） | 端点变更未确认前不覆盖 baseUrl、不发送；另接缝测试验证确认后更新发送与二次变化拦截 |
| T38 | 演示任务切换为真实环境 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveLRedTest.kt`（方法含 `t38_demoQueuedTaskManualSendIntoRealEnvMustRequireExplicitCostReview`） | demo=true 切真实环境未经显式费用/环境复核不发送、原 demoMode 不先被覆盖 |
| T39 | 复核窗口生成期间输入新正文 | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t39_reviewWindowNewTextKeepsBInComposerAndPersistsB`） | A 发送成功且输入框与持久草稿均为新正文 B（另 t39b 覆盖 staged.update 附件不被清/混发） |
| T40 | 输入框有新正文时打断发送失败 | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t40_interruptFailureNewTextDoesNotMixOldAttachments`） | 保留新正文 B 且不混入旧附件 A，原 A 整体转存失败草稿列表 |
| T41 | 输入框有新附件时原任务失败 | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t41_interruptFailureNewStagedOnlyDoesNotMixOldText`） | 保留新附件 B 且不混入旧正文 A，原 A 完整保留在失败列表 |
| T42 | 失败草稿恢复期间真实销毁 ViewModel | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t42_realViewModelStoreClearDuringRestoreKeepsDraftRecoverable`） | 真实 ViewModelStore.clear() 触发 onCleared 后持久存储仍含完整 A |
| T43 | 纯附件失败草稿所有文件失效 | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t43_pureAttachmentFailedDraftMissingFilesAndCorruptKeepOriginalRows`） | 纯附件全失效与清单损坏原记录均保留，原文件名线索不丢 |
| T44 | 重试复制期间删除 A 并用同键写入 B | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t44_retryCopyABASameKeyReplaceDoesNotSendAOrDeleteB`） | ABA 同键替换：不生成 A 队列快照、不删除 B 行、不删 B 附件 |
| T45 | staged.update 增删附件 revision 变化 | `app/src/test/java/com/example/dalyoko/ui/chat/ComposerTrackedStateFlowJvmTest.kt`（方法含 `stagedUpdateAddAndRemoveBumpsRevision`） | 纯 JVM 验证 update/compareAndSet/emit/tryEmit 与仪器端 vm.staged.update 均递增 revision |
| T46 | 持久任务创建期间重复点击 | `app/src/androidTest/java/com/example/dalyoko/ui/chat/R7WaveMRedTest.kt`（方法含 `t46_doubleTapPersistentScheduleCreatesOnlyOneTask`） | 连击 3 次只生成 1 个持久任务且不并发进入创建临界区 |
| T47 | 检查点 A、C 普通队列纯文本消息 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveNContextAndToolsRedTest.kt`（方法含 `t47_queuePlainTextWithCheckpointACIncludesBothInFinalModelRequest`） | 自动续发第 2 轮最终模型请求 file_id 恰为 A、C 两个附件块且不含 B |
| T48 | 检查点 A、C 普通队列新增 D | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveNContextAndToolsRedTest.kt`（方法含 `t48_queueNewDraftDWithCheckpointACIncludesACDInFinalModelRequest`） | 最终模型请求恰含 A、C、D 三个附件且不含 B；另 n75 测试防后加检查点附件混入 |
| T49 | 固定空根任务重新绑定凭据 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveNContextAndToolsRedTest.kt`（方法含 `t49_rebindFixedNullRootTaskPreservesNullBranchAndDoesNotAbsorbFutureMessages`） | branchLeafId 与快照 expectedLeaf 保持 null，执行计划不吸收未来消息 |
| T50 | Anthropic 起始 input 为 null | `app/src/test/java/com/example/dalyoko/harness/R7WaveNProtocolRedJvmTest.kt`（方法含 `t50_anthropicStartInputExplicitNullRejectedToolExecutionsZero`） | content_block_start input:null 不退化为 {}，工具执行 0 次、toolIsError=true |
| T51 | path:null 或 paht 拼写错误 | `app/src/test/java/com/example/dalyoko/harness/R7WaveNProtocolRedJvmTest.kt`（方法含 `t51a_filesListOptionalPathExplicitNullRejectedNotExecuted`） | path:null 与 paht（t51b）均被真实 FileListTool 拦截 0 执行；enum/上下限/长度/嵌套/数组递归校验（t51c） |
| T52 | 多个缺索引工具调用匿名交错续传 | `app/src/test/java/com/example/dalyoko/harness/R7WaveNProtocolRedJvmTest.kt`（方法含 `t52_interleavedIndexlessAnonymousFragmentsMustNotMixArgsOrExecuteWrongBatch`） | 第 3 片边界整批拒绝执行 0 次且全部 toolIsError=true；单调用续传与 index 交错正对照（t52b）兼容 |
| T53 | 成功工具正文以 ERROR 开头 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveNContextAndToolsRedTest.kt`（方法含 `t53_toolErrorMetaConsistentAcrossTaskCenterWireReplayAndSimulatedRestart`） | 当轮工具成功、任务中心已返回、下轮回放与重启回放 toolIsError=false，JVM 验证 Anthropic is_error=false |
| T54 | 相同非法参数重复出现 | `app/src/test/java/com/example/dalyoko/harness/R7WaveNProtocolRedJvmTest.kt`（方法含 `n83_t54_invalidArgsAlternatingKeyOrderHaltsBeforeMaxSteps`） | 字段顺序置换语义等价签名在 4 次内死循环终止（TOOL_ERROR 非 MAX_STEPS）；缺工具/用户拒绝同测 |
| T55 | 试做增量数据库提交后写文件失败 | `app/src/androidTest/java/com/example/dalyoko/harness/trial/R7WaveOTrialSnapshotRedTest.kt`（方法含 `t55_postDbCommitSnapshotWriteFailureNoMixedDbV2FileV1`） | DB 与持久目录版本一致不混搭，分支进入 RESULT_REVIEW/FAILED 待核对态 |
| T56 | 试做旧目录移走后断电 | `app/src/androidTest/java/com/example/dalyoko/harness/trial/R7WaveOTrialSnapshotRedTest.kt`（方法含 `t56_powerLossAfterOldDirMovedStartupRecoversConsistentAndIdempotent`） | 断电后启动恢复重建可读正式目录并清理孤儿目录，两次恢复幂等 |
| T57 | 新目录提交后清理旧目录前断电 | `app/src/androidTest/java/com/example/dalyoko/harness/trial/R7WaveOTrialSnapshotRedTest.kt`（方法含 `t57_powerLossAfterNewDirMovedBeforeBackupCleanupStartupKeepsV2AndCleansLeftovers`） | 识别有效 V2 正式目录、清理遗留 .bak 旧目录、DB 保持已提交版本且二次恢复幂等 |
| T58 | 大参数分成大量匿名流式片段 | `app/src/test/java/com/example/dalyoko/harness/R7WaveNProtocolRedJvmTest.kt`（方法含 `t58_largeArgsManyAnonymousFragmentsPerformanceMetrics`） | 2928 片 / 120011 字符逐字符精确还原，记录耗时与堆增量指标 |
| T59 | 文件回滚 1000 文件、10000 条操作 | `app/src/androidTest/java/com/example/dalyoko/harness/R7WaveOT59RollbackBenchmarkTest.kt`（方法含 `t59Rollback1000Files10000OpsRecordsQueriesTimeAndQueryPlan`） | 全量读取 1 次、1000/1000 恢复 0 失败 0 冲突，记录耗时与 EXPLAIN QUERY PLAN |
| T60 | 工具审批 UI 连续独立运行 | `app/src/androidTest/java/com/example/dalyoko/harness/AgentApprovalUiInstrumentedTest.kt`（方法含 `fun filesEditApprovalShowsLineDiffPreviewInsteadOfRawJson`） | 根因定位为夹具多 AppContainer 后台事务撞 db.close；修复后 30/30 次独立进程连跑全过 |

**T20 持久任务与服务商环境三态语义表（与源码注释、测试和 UI 提示统一）**：

| 情况 | 代码路径 | 执行 / 暂停结果 |
| :--- | :--- | :--- |
| 1. 无快照历史任务（`task.snapshotId == null`） | 跳过快照 `admit` 分支，按任务原 `providerProfileId` 构造计划 | 按原绑定服务商独立路由执行，不要求当前激活服务商相同，也不自动改发到切换后服务商 |
| 2. 有快照任务，等待期切换当前激活服务商 | `executeScheduledTask` → `admit(fixedBranchAnchor=true)` → `validate(checkActiveProfile=true)` | 保守暂停返回 `RESULT_UNKNOWN`、0 条 `agent_runs`、新端点 0 请求，任务保持 `PENDING_CONFIRM`、快照转 `PAUSED` 待复核 |
| 3. 有快照任务，原绑定服务商配置/凭据/演示/权限版本变化 | 同上 `admit` → `validate` 环境核对 | 同样保守暂停返回 `RESULT_UNKNOWN`、0 模型运行、保持待确认；可经显式「按当前环境重绑」刷新环境冻结值（保留原 `branchLeafId` 空根）后再确认执行 |

- **按拍板未做的大项与原因**：按本人拍板排除的大型新功能/重构并记录原因：①建议五 Run Inspector 运行详情审计（新增跨表审计 UI 与导出脱敏体系，属新平台功能而非本轮缺陷修复）；②建议六拆分 ChatViewModel 为 9 个控制器（大重构在冻结前会扰动已修复行为面，本轮以行为修复与发送复核/草稿路径收敛为主）；③§十二 统一崩溃恢复中心（需统一各模块恢复决策模型与新页面，属独立功能里程碑）；④§十二/插件市场相关仅第 7 节离线技能扩展中心已在独立分支 feature/skill-marketplace（最终 72f342cc85f5）完成并单独试用，按既定边界不合并进本轮冻结 main，第 8 节插件工坊不在本轮实施。建议七大规模 100 次固定次数 stress 属工程建议而非课程要求；本轮已采纳其更关键的『可控挂起点/CompletableDeferred 闸门替代纯 sleep 猜时序』原则编写新增竞态测试。

**R8-BUG-1..4 与 LOW 1–8 覆盖对照表（`main` 侧）**：

| 编号 | 范围 | 修复要点 | 测试证据 |
| :--- | :--- | :--- | :--- |
| R8-BUG-1 | Terminal 进程树清理 | killProcessTree 条件二次扫描、execute 单次 CAS 树杀与 synchronized 互斥；killPidSafely 仅对仍存活非僵尸 pid 回退外部 kill 且 waitFor(150ms) + 三流关闭 | R8DeviceHardeningRedTest#r8Bug1*（RED 目标失败→GREEN 6/6） |
| R8-BUG-2 | ReDoS 预检与字符类解析 | 删除重复 if；classFirst 深度/前导 ] 状态栈；scanGroupInnerFlags 跳过转义与字符类；公共前缀交集法识别 (a|a)/(a|aa) 且不误伤 (ab|cd)/(ab|ac) 与转义量词 | R8HardeningJvmRedTest#r8Bug2*（2 项 RED→GREEN） |
| R8-BUG-3 | Docx DTD 预扫描与解压内存 | 按 BOM/首字节识别 UTF-32LE/BE、UTF-16LE/BE、UTF-8 码元直读扫描（零 String 拷贝），跳过 CDATA 与注释；readZipEntryLimited 定页直读严格按 maxBytes 封顶+1 字节探测 | R8HardeningJvmRedTest#r8Bug3* + AgW1DocAndSanitizerRedJvmTest |
| R8-BUG-4 | Trial 目录删除 | Files.isSymbolicLink 先判软链只删链接不跟随目标；ownerOnly=true 目录先授权再 O(N) file.delete() | R8DeviceHardeningRedTest#r8Bug4* + AgW4DeviceRedTest + V7Acceptance |
| LOW-1..8 | 低优先级打磨与错字 | toolTruncated 由 truncatesToolOutput 钩子标记；spill 文件名哈希+实例标签+序号；ApiKeyStore catch(Exception)；脱敏路径/未闭合引号/单引号；哈希读取失败文案；去冗余 also；mkdir 结果检查；报告 Myer→Myers、超时→超时 | 锁定 RED + R8LowSanitizerPostSeamJvmTest / R8LowPostSeamInstrumentedTest（后置非 RED） |

**EXT 分支同步与 EXT-BUG-1/2 闭环（独立分支 `feature/skill-marketplace`，不并入课程评阅 `main`）**：

- **EXT-CRITICAL-1（分支落后 `main`）已解决**：采用 merge 方式将干净验证的 `main` 代码提交 `ef754cb95faa3d2e66bc24ef7871880a03c2b95c`（含 Wave P 与 Wave R8 全部生产修复）合并进 `feature/skill-marketplace`（git merge（非 rebase 不改写远端历史；原分支基线 5aba0582 与 main 代码提交均为祖先，REST fast-forward 推送）），脚本已断言：① `main` 该代码提交是分支最终提交 `72f342cc85f5b68e981c467a3c610a40ab81adfd` 的祖先；② `main` 全部 11 份锁定 RED 测试文件在分支与 `main` 之间逐字节零 diff；③ 分支 Room v11 与构建配置相对基线 `5b4627d` 同样零 diff；④ 远端分支已核验 SHA == `72f342cc85f5b68e981c467a3c610a40ab81adfd`。
- **EXT-BUG-1（启用并发与错误处理）**：`enable` 读-判-写关键段以互斥锁串行并在锁内重读状态；`userSkillNamesProvider` 不再 `runCatching` 吞异常——`CancellationException` 原样上抛，其他 I/O/读取异常 fail-closed 返回非空中文原因且不启用；`conflictReason` 仅在对方 `enabledEffective == true`（真正有效启用）时拦截并提示已保留先启用命令（对方 `NEEDS_REVIEW`/`HOST_UNSUPPORTED` 不再假占用）。测试证据：ExtConflictParityJvmTest 的 extBug1NeedsReviewOtherParityAllowsCommandEnable 与 extBug1HostUnsupportedOtherParityAllowsCommandEnable 在未修生产代码 b8c0ca58 上 2/2 真冲突 RED → GREEN 2/2（SHA 字节一致）；ExtAuditHardeningJvmRedTest 的并发 TOCTOU、I/O fail-closed、取消传播等 7 个有效方法在最终代码逐次独立 7/7 通过（另 2 个漏 add(B) 的夹具方法按上面披露保留原样）。
- **EXT-BUG-2（目录与提示词边界加固）**：资产目录读取改为有界流式读取（超过 `MAX_CATALOG_BYTES` 即拒绝，流式接缝后置测试非 RED）；目录字符串字段拒绝 Unicode 双向控制/格式符（`U+202E` RLO、`U+200E` 等 FORMAT 类）与除制表/换行外的控制字符；`ExtensionCatalogParser` 与 `renderExtensionPrompt` 双层拦截/转义正文中的闭合标签逃逸（普通正文仍原样保留一次，既有测试契约不变）。测试证据：ExtAuditHardeningJvmRedTest 的 extBug2CatalogRejectsBidiOverride…、extBug2CatalogRejectsTemplateClosingTag…、extBug2RenderPromptNeutralizesClosingTag… 在 RED 断言失败，GREEN 全部通过；ExtensionStreamBoundPostSeamJvmTest（后置非 RED）验证流读取恰停在 maxBytes+1 字节。
- **EXT 分支测试与独立桌面试用包**：分支 JVM 锁定测试 `ExtAuditHardeningJvmRedTest` 在合并基线 `b8c0ca58` 上正式 RED 8/9 项 AssertionError 失败（正对照 1 项通过，0 error）。GREEN 阶段发现该类有 **2 个方法夹具漏写 `repo.add(B)`**，在 RED 时被“请先添加该扩展”早退挡住未真正测到冲突分支（夹具前置缺陷，RED 假阳性如实披露）：锁定测试文件未改（SHA `740e3eddf145b6f2040d7c4592cdce495addd708c39be55647f0bf73ea58fca9`），最终代码整类为 **7/9**（`firstPassAllGreenOnFinalCode=false`），其余 **7 个有效方法逐次独立 Gradle 运行 7/7 通过**。另写补齐 `add(B)` 的等价 `ExtConflictParityJvmTest`（2 项，测试文件 SHA-256 `47911f00b3807264866ed11cf9b4e4c45832c611ef57b536dbc894e42232dd86` RED 与 GREEN 字节一致）：在未修生产代码 `b8c0ca58` 上取得 **2/2 AssertionError RED**（脚本断言失败信息含“已保留/重名”冲突提示且不含“请先添加”，证明真走到 `conflictReason`），GREEN **2/2** 通过；流式有界目录读取后置接缝测试（非 RED）2/2 通过。分支全量 JVM 共 **82 套件 407 项**（跳过 2 项）：原始失败 **2 项**、错误 0 项，失败项恰为上述 2 个已披露夹具方法，**除这 2 个已披露夹具方法外其余全部 0 失败（0 error）**；分支隔离包设备回归 **10/10 类 53 项全部首轮独立进程通过**（覆盖分支 4 个扩展设备测试类：ExtensionMarketExistingApiRedTest、ExtensionSection75AcceptanceInstrumentedTest、ExtensionReviewFullTextUiRedTest、ExtensionCenterUiInstrumentedTest；以及 main 的队列链/回滚/审批/原子替换回归类：R7EnqueueBranchRaceRedTest、R7WaveLRedTest、R8DeviceHardeningRedTest、V85ReliabilityAndBackupInstrumentedTest、AgW4DeviceRedTest、R7WaveMReviewParityTest）。分支最终提交 `72f342cc85f5b68e981c467a3c610a40ab81adfd` 已推送到远端 `feature/skill-marketplace`（未合并进 `main`）；桌面独立试用包 `DALYOKO-8.6.2-extension-center.apk` 已由该分支提交重新打包（SHA-256 `547c4dc1e4067df813d0cce435b6b87953ab711c3995afbd38498834aedc4413`、大小 16808532 字节、证书 `96e067ed...` 与 `main` 原签名一致，非 debuggable，未装机、未发 GitHub Release），与桌面 `DALYOKO-8.6.2-release.apk`（`main` 冻结正式试用包）分开命名、互不覆盖。

## 干净全量首轮 Lint 拦截闭环（NewApi 兼容修复）
- **干净无缓存构建首轮捕获的 minSdk 兼容问题闭环（如实记录）**：第一轮对代码提交 `c59bcc453150a380ccdaaa29637deb34daae8f04` 执行干净 `git archive --no-build-cache` 构建时，`:app:testDebugUnitTest` 通过，但 `:app:lintDebug` 报 **1 个 `NewApi` Error**：`FileSearchTools.kt` 中 `ArrayList.removeLast()` 在 JDK 25 编译类路径下绑定到 Java 21 `SequencedCollection.removeLast()`（要求 API 35，项目 `minSdk = 26`），构建在 Lint 阶段中止、未进入隔离仪器全量阶段。修复改为自 API 1 即存在的 `stack.removeAt(stack.size - 1)`，本地增量 `:app:lintDebug`（0 Error）与 `AgW3RegexReDoSRedJvmTest` 均 BUILD SUCCESSFUL，随后在该修复包含在内的最终代码提交上重新从头执行完整干净构建与全新目录全量测试（不沿用首轮部分结果）。

## Antigravity 静态审查修复 Wave 4（BUG-14 / BUG-17 / BUG-18 / BUG-19 / BUG-20 / BUG-21 与 CI 文案校准）

- **试做持久副本目录原子替换（BUG-14）**：`TrialManager.persistBranchSnapshotFiles` 去掉「先 `final.deleteRecursively()` 再 `renameTo`，失败降级合并拷贝」的非原子做法，改为「新目录写齐校验 → 旧目录改名暂存为 `.bak-` 兄弟目录 → 新临时目录改名为正式目录 → 成功后再清理备份」；改名失败直接抛错不降级混拷，旧目录进入 `.bak` 后若新目录落位失败自动恢复旧目录（不在失败分支删除 `.bak` 以免丢旧版），清理备份前递归恢复可写权限（旧目录含只读子目录也可清干净，不残留旧文件混入新快照）。
- **工作区备份恢复空目录删除校验（BUG-17）**：`WorkspaceBackupEngine.restoreEntriesFromZipToEmptyDir` 对已有空目标目录的 `delete()` 检查返回值且确认目录已消失（失败抛明确中文错误「可能被占用或无权限删除」，不进入含糊的重命名失败文案），SHA-256 十六进制格式化统一显式传 `Locale.US`。
- **LaTeX 渲染状态键（BUG-18）**：`LatexFormula` 的 `rendered`、`failed`、`contentHeight`、`contentWidth` 的 `remember` 键全部加入 `engine`，WebView 引擎实例被替换时立即重置旧的已渲染/失败/尺寸状态。关于「多公式共用一个 WebView」建议未采用：Android 中同一个 `View` 实例同时只能拥有一个父容器，列表中同时展示的多条公式若共用同一 WebView 实例会抛 `already has a parent` 视图异常，故保留每公式独立引擎视图的正确架构。
- **设备工具与本地备忘录（BUG-19）**：`device_open_url` scheme 统一小写后校验 `http/https` 并新增非空 `host` 检查（`https://`、`http://`、`https:///path` 在启动 Activity 前直接抛 `IllegalArgumentException` 拒绝）；`DeviceBridge.openApp` 的链接路径判断改为大小写不敏感前缀；写本地笔记的 `mkdirs()` 失败显式抛 `IOException`；读取笔记时先拒绝原始路径为符号链接的文件，并在全量读入内存前限制单文件不超过 1 MiB（canonical 包含检查仍保留）。
- **ChatViewModel 协程取消与模型列表竞态（BUG-20）**：`addBudgetToBlockedPool` 捕获 `Exception` 时优先重抛 `CancellationException` 不吞取消；`loadModels` 在两次挂起加载前后均核对当前激活服务商 ID 与演示开关未变化，切换服务商后晚到的旧模型列表不再覆盖新服务商列表。
- **PDF 导出宽表与 StaticLayout（BUG-21）**：`MarkdownTable` 单元格排版宽度去掉会超出窄列宽的 `20px` 下限（改为 `(colW - 12).coerceAtLeast(1)`，30 列时实测单元格 `StaticLayout.width` 不再大于列宽 `colW`，避免相邻列文字重叠越界）；`MarkdownMathBlock` 由弃用的 7 参 `StaticLayout` 构造器改为与文件其他处一致的 `staticLayout(...)` Builder 辅助函数。
- **INAPP-2 CI 文案校准（仅改标签）**：`ci/android-ci.yml` 第 49 行步骤名由声称 `R8/lintVital` 改为如实描述 `assembleRelease, lintVital; R8 minification is disabled by project config`。按用户拍板边界不改 `app/build.gradle.kts`（不启用 R8、不改 release 签名配置），保留 `app/build.gradle.kts` 相对基线零 diff 与桌面原签名 Release APK 覆盖升级兼容。
- **本报告中经核对不照搬的条目与原因（诚实记录）**：①BUG-12（`exportSchema=false` 改 `true` 与 `AppDatabase.kt` 改动）不改——守住 Room v11 实体/`@Database` 文件与 `app/schemas` 相对基线零 diff 的冻结承诺；②INAPP-3（搬到 `.github/workflows/`）不改路径——推送凭据无 `workflow` scope，远端会拒绝引用 workflow 路径的 tree 写入，`ci/README.md` 已有说明；③INAPP-4 中的 `DALЁKO`（西里尔 `Ё`）为项目有意采用的双语双关展示名（对应 delёko / DALYOKO），予以保留并特此说明，`daleko_secrets`、`KEY_ALIAS` 为既有已安装用户凭据存储键名，保持不变以防丢 Key；④INAPP-5 课程报告封面姓名与院系为课程评分标准明确要求，本地路径文件只存本机不进 git；⑤ARCH-1 / God File 拆分（2000 行级 ViewModel 等）与 MCP 运行时属于后续专门规划，不在本轮 BUG 修复中做大拆大建；⑥第 7、8 节（手机离线技能商店「扩展中心」与插件工坊「做成技能/我的创作」）属于用户指定放在本轮修复交付之后再实现的新功能提案。

## Antigravity 静态审查修复 Wave 3（BUG-7 / BUG-8 / BUG-15 / BUG-16 与 Harness 死循环防护、生命周期 Hook）

- **启动初始化顺序（BUG-7）**：`AppContainer` 启动时的 `persistentTaskScheduler.recoverOnStartup()` 与 `trialManager.recoverOnStartup()` 改为在同一协程内先 `recovered.await()`（数据库中断标记与迁移断电恢复完成）并等待首次 DataStore 配置（演示开关、服务商列表）就绪后再顺序执行，不再与库恢复并发启动，也不再在启动任务中提前触碰懒加载单例；保留 `isDemoModeActive()` 等同步读取接口并如实说明首次 DataStore 发射前的异步填充窗口（核心读写路径均通过 `Flow.first()` 取最新值）。
- **终端子进程清理与风险提示（BUG-8）**：`TerminalRunTool` 在超时、协程取消及 `finally` 清理时不再只调用 `process.destroyForcibly()` 杀 `/system/bin/sh`——新增通过 `/proc/<pid>/stat` ppid 树收集同 UID 派生后代进程（兼容 Android `java.lang.UNIXProcess` 私有 `pid` 字段读取），先杀后代再杀根进程（两遍扫描捕获新建子进程），正常结束路径也清理残留子进程，解决孤儿后台循环继续占 CPU/写文件及持有管道问题；Android `UNIXProcess` 无公开 `pid()` 方法的限制已实测处理，非 Android 平台回退原有 `destroyForcibly`。设置页开启 `terminal_run` 时新增红色安全提示，明确说明其以 App 沙箱权限运行、可读取应用私有目录数据库与凭据密文（非 root 隔离沙箱），工具仍默认禁用且每次调用需审批。
- **文件检索 ReDoS 与取消检查（BUG-15）**：`FileGrepTool` 新增正则结构预检 `hasHighBacktrackPattern`（在零新增依赖前提下拦截嵌套量词 `(a+)+` 与高次数通配符组重复如 `^(?:.*a){30}$`——后者实测在 JDK 25 OpenJDK 与 Android ICU 两端均造成超 1.5 秒卡死，而常见 `(a+)+$` 已被新引擎自动占有优化所以未卡死，如实区分），命中时抛带中文说明的 `IllegalArgumentException` 且不进入匹配；文件循环与每 32 行循环加入 `ensureActive()` 使协程取消及时生效。保留 Java/Android 自带 Pattern 引擎，未引入 RE2J 等新依赖。
- **Diff 编码与解析一致性（BUG-16）**：`DiffSnippetCodec.encode` 在标记头写入真实 `truncated` 折叠行数；`parse` 改为只匹配**行首独立标记行**（正文行带 `+ `/`- `/`  ` 前缀，其中的 `<<<END_DALYOKO_DIFF>>>` 子串不再导致提前截断），计数优先采用头部声明的总 `added`/`deleted`/`truncated`（无 `truncated` 属性的旧字符串从折叠提示行推导），同时保持未截断时计数不变与 `lines` 可见行结构兼容。
- **Harness 可扩展性与防死循环（对应外部报告第 6 节 #1、#3 与推荐优先级）**：新增轻量 `AgentHook`（`beforeModel` / `beforeTool` 可否决未执行工具 / `afterTool` 可后处理输出 / `onStop`）与 `ToolOutputSpillHook`（超大输出写外部文件、上下文只留首尾摘要+路径并标 `toolTruncated`）。`AgentEngine` 与 `TaskCoordinator` 支持注入钩子列表，**默认空列表完全透传**（不改变既有工具输出契约），钩子异常用 `runCatching` 隔离绝不破坏工具结果配对或丢失成功结果。`ToolDoomLoopDetector` 在连续 4 次同参同错失败或连续 3 轮双工具固定错误交替时提前停机（复用既有 `TOOL_ERROR` 映射 FAILED），停机前排空补齐当前批次剩余 `unanswered` 工具结果，严格保证 `tool_calls` 配对完整。
- **第 6 节中经核对未改动的建议（保留边界并说明原因）**：①不扩展子代理 `CHILD_TOOL_NAMES` 加入 `files_grep` 等工具——`V8BossAcceptanceInstrumentedTest` 明确断言「子代理白名单不应因 V8 扩张」，`ExecutionPolicy` 子代理工具集同步依赖它；②不在 `AgentEngine` 做并行只读工具执行——当前 `steps`/`messages`/`unanswered` 共享可变列表、`ApprovalHandler` 顺序与 Steer 插话取消窗口均依赖串行确定性，强行并行存在并发修改与审批竞态；③跨进程断点按步恢复、`run_steps` 父子 Span 表/列、MCP 动态插件运行时按 Room v11 与既定边界留待专门设计。

## Antigravity 静态审查修复 Wave 2（BUG-5 / BUG-6 / BUG-9 / BUG-10 / BUG-13 协议、预算与网页抓取）

- **结构化工具结果标记与 Anthropic `is_error`（BUG-5 / Section 6 #5）**：`AgentMessage` 新增默认参数 `toolIsError: Boolean? = null`、`toolDurationMs: Long? = null`、`toolTruncated: Boolean? = null`（纯内存 DTO，不进 Room 表）；`AgentEngine` 在工具成功执行（即使返回文本以 `"ERROR:"` 开头）标 `toolIsError=false` 并记录真实执行毫秒数，在工具不存在、参数非法、审批拒绝与执行异常分支显式标 `toolIsError=true`；`AnthropicApi` 改为优先读取结构化标记（未设置时保留旧前缀回退兼容历史回放），彻底消除「日志正文以 ERROR: 开头被误报工具失败」的假阳性与中文拒绝/失败提示漏标 `is_error` 的假阴性。
- **Anthropic SSE 完整终止与预算关联（BUG-6）**：流必须在收到 `message_stop` 后才视为正常完成——即便收到 `message_delta`（含 `stop_reason`）后断连也不再静默接受，统一抛「流式连接在完成前关闭（缺少 message_stop）」（现有测试流均含 `message_stop` 全过）；`budgetGate.withAttempt` 显式对齐 DeepSeek 传入 `logicalRequestId` 与 `parentAttemptId`。
- **DeepSeek/OpenAI 兼容流式槽位边界（BUG-13）**：当片段既无 `index` 又无 `id` 时，若上一槽位已有工具名而当前片段再次携带新工具名、或上一槽位参数已是完整 JSON 对象而当前参数以 `{` 重新起始，则分配新槽位避免背靠背两次调用参数拼接；单片续传（仅首片带 name）与带 `index` 交错多调用逻辑不变，并去掉 `lastTouchedSlotKey!!` 强解包。
- **BudgetGate 溢出与口径说明（BUG-9）**：`previewEstimate`、`addPoolBudget` 与 `reservePermit` 中所有 `longValueExact()` / `Math.addExact` 及预留总额相加纳入 `try/catch ArithmeticException`，溢出统一转为带中文说明的 `IllegalArgumentException`（不再是裸 `ArithmeticException` 或 Long 静默回绕），不生成错误账本行；以 KDoc 明确每日预算默认按设备本地日历日划分（可注入 `dayKeyProvider` 固定时区），保持既有账本日键兼容。
- **WebFetchTool（BUG-10）**：UTF-8 响应在 512 KiB 截断时复用 `decodeUtf8PreviewSafe` 去除不完整多字节尾字符，不再产生 U+FFFD；`stripHtml` 增加十进制与十六进制数字实体解码（含代码点范围与代理项合法性检查）；`User-Agent` 由写死的 `DALYOKO-Harness/0.1` 更新为 `DALYOKO/8.6.2`；`redirectSafeClient` 在开启公网地址防护时包装底层 `Dns` 校验真实连接解析结果，缩小自定义 `client` 下的 DNS rebinding 窗口。

## Antigravity 静态审查修复 Wave 1（BUG-1 / BUG-2 / BUG-3 / BUG-4 / BUG-11 安全与文档边界）

- **ApiKeyStore（BUG-1）**：`load()` 解密/Keystore 异常时不再调用 `clear()` 静默永久删除用户已存密文与 IV，也不再改版本号；新增 `KeyLoadFailureKind` 分类与 `lastLoadFailureKind`/`lastLoadFailureMessage` 查询接口区分瞬态密钥库异常、密钥永久失效与密文校验失败；`save`/`load`/`clear`/`hasKey`/`credentialVersion` 统一共享锁串行化（版本递增不丢更新、并发首次生成密钥不触发 `KeyPermanentlyInvalidatedException`）；`hasKey()` 显式 `validatedId` 校验。`PREFS_NAME`/`KEY_ALIAS` 保持不变，已存凭据不受影响。
- **DocxCodec（BUG-2、BUG-11）**：两处 ZIP 条目读取全部去掉无界 `zis.readBytes()`，改为有界 16 KiB 分块流式读取与累计预算检查；`readToMarkdown` 只缓冲正文、关系与编号 3 个必要 XML，媒体等无关条目只流式计数并计入总解压上限，超限直接抛友好中文异常不 OOM，条目数上限 10,000。`esc()` 剔除 U+FFFE/U+FFFF 非字符与孤立 UTF-16 代理项并保留合法 emoji 代理对；`parseXml` 采用「解析前字节级拦截 DOCTYPE/ENTITY（含 UTF-16）+ 尽力开启 SAX 安全特性并仅记录真实生效项 + 严格 EntityResolver 拒绝外部实体」三层防护，兼容 Android Expat 不支持部分 SAX 特性的实际情况。
- **DalyokoBackupCrypto（BUG-3）**：PBKDF2 派生后擦除中间 `encoded` 字节数组、密码副本以 NUL 字符清零；新增加密 `.part-*.tmp` 与解密 `.dec-*.tmp` 同目标超 10 分钟遗留临时碎片清理（不触碰其他目标名或新写入的并发临时文件、不触碰用户自定义文件），并在注释与文档中说明流式 AES-GCM 先写临时文件后验 tag 再原子替换的设计取舍。
- **DiagnosticSanitizer（BUG-4）**：修复 JSON 引号值 `"apiKey": "..."` / `"password": '...'` 漏脱敏；补 `x-api-key` 请求头与 JSON 形式 `Authorization` 脱敏；新增 Gemini `AIza`、GitHub `ghp_`/`github_pat_`、AWS `AKIA`/`ASIA`、JWT `eyJ...` 前缀识别；路径脱敏覆盖任意盘符多级路径（不只用户目录盘符）及 POSIX `/Users/<name>`、`/home/<name>`。品牌显示名保持原样。

## 8.6.2 外部第五轮可靠性审查修复（Wave K：模型协议与文件回滚可靠性，N66 / N67 / N68 / N70）

- **Wave K 定向回归兜底修正 Wave J 初版 T20 过宽状态改写（如实记录）**：Wave J 初版曾在 `executeScheduledTask` 外加一段「`task.providerProfileId != activeProfile.value.id` 就 upsert 改写任务为 `PENDING_CONFIRM` 并暂停快照」的自定义拦截，在 Wave K 回归 `HarnessAndQueueBugfixInstrumentedTest.scheduledTaskFailureBeforeCommitNeverReusesOldCompletedRun` 中被实证抓出——该测试任务（`snapshotId = null`，绑定非当前激活的已删自定义服务商，预期快速失败离开 `PENDING_CONFIRM`）被这段外部 upsert 把状态改写卡在 `PENDING_CONFIRM` 直至 15s 超时。现已**彻底移除该自定义状态改写块**，恢复既有分层语义并由 T20 seam 实测钉死：①快照持久任务走既有 `sendSnapshotManager.admit`（默认 `checkActiveProfile = true`），当任务等待期间用户切换激活服务商时返回 `RESULT_UNKNOWN`（原因「活动服务商已切换…请重新确认服务商后发送」），实测 **0 个 `agent_runs`、新端点 0 个 TCP 连接**、任务保持 `PENDING_CONFIRM` 待重新确认；②非快照持久任务按自身绑定 `providerProfileId` 由 `TaskCoordinator` 解析服务商与凭据快速失败/执行，不被外部 upsert 卡死在 `PENDING_CONFIRM`；③`HarnessAndQueueBugfixInstrumentedTest` 与更新后的 T20 seam 测试同轮全过。


- **N66 工具参数损坏拒绝执行并反馈模型**：`ToolCall` 新增默认参数 `argumentsError: String? = null`（纯 Kotlin DTO 非实体）；`AnthropicApi` `ToolBlockAccumulator.build` 对截断/非法 JSON、JSON 数组/null/标量或 `content_block_start` 非对象 `input` 保留原始字符串到 `argumentsJson` 并填 `argumentsError`，绝不把损坏参数替换成 `{}`。`AgentEngine` 在工具审批与执行前统一调用 `validateToolCallArguments`（检查 `argumentsError`、必须是合法 `JsonObject`、按工具 `parametersJson` 声明校验 present 属性类型 string/integer/number/boolean/object/array 及 required 键存在），校验失败**不审批不执行**（实测执行次数为 0），写入错误步骤并 `emit` 带原 `toolCallId` 的结构化 `TOOL` 错误消息反馈给模型重新生成参数，保持工具配对不变；合法 `{}`（如 `files_list` 无 path）与合法字符串参数照常执行。
- **N67 空响应不误记成功、暂停队列且保留费用记录**：`AgentStopReason` 新增 `EMPTY_RESPONSE`；`AgentEngine.run` 新增参数 `allowEmptyFinalResponse: Boolean = false`（置于 `initialMessages` 后保留 `visibleToolNames` 为末位函数参数兼容尾随 lambda）。无工具调用且 `content.isBlank()`（含仅 `[DONE]`、仅 usage、纯空白、仅 reasoning 无最终正文）且未显式允许空输出时，不发空白助手消息，记录明确 ERROR 步骤并返回 `EMPTY_RESPONSE` 与剩余插话；`TaskCoordinator` 显式映射 `EMPTY_RESPONSE -> RunStatuses.FAILED`（错误文案取自模型空响应步骤），既有 `ChatQueueDrainer` 对非 COMPLETED 结果自动暂停后续队列逻辑随之生效；预算 `withAttempt` 已在请求内按 usage 结算，真实费用账本完整保留；`allowEmptyFinalResponse = true` 特殊调用正常 `COMPLETED`。提前断流仍走 `MODEL_ERROR` 不变。
- **N68 缺 index 流式工具片段归属隔离**：`DeepSeekApi` 工具累积器由 `SortedMap<Int, …>`（`index ?: 0` 把所有缺 index 调用并入槽 0）改为按槽位 key 的 `LinkedHashMap`：显式 `index != null` 用 `idx:<index>`；缺 index 但有非空 `id` 用 `id:<id>`（不同 call ID 各自独立成槽）；无 index 无 id 的续片归入 `lastTouchedSlotKey`（单调用跨 chunk 无 id 续片兼容保留）。累积器检测同槽位冲突的非空 `id`/`name` 变化并置冲突错误，非法拼接 JSON 也标记 `argumentsError` 交 `AgentEngine` 拒绝执行。
- **N70 回滚因果顺序与 O(F·R log R) 重复全表重排优化**：利用 SQLite 隐式 `rowid`（插入顺序严格递增、不占实体列、不进 Room schema JSON/identityHash）等价充当审查建议的单调 `operationSequence`——`FileOperationDao` 的 `getByRun`、`getAllForPath`、`getLatestForPath` 改为 `ORDER BY rowid ASC/DESC`（仅改 `@Query` 字符串，不改任何 `@Entity`/索引/`app/schemas`），`FileRollbackManager.allRunOps` 去掉 Kotlin `compareBy(createdAt, id)` 重排（避免同毫秒随机 UUID 字典序把 A→B 与 B→C 颠倒或系统时钟回拨打乱顺序），`opsForSnapshot` 保持输入顺序过滤。回滚循环内在路径锁下只调用 `getAllForPath` 读取当前路径记录做新鲜性校验，不再逐文件全表重查 `allRunOps`（实测 100 文件 1000 操作全量读取计数器 `fullRunOpsFetchCountForTest == 1`）；`rollbackDiff` 复用已读取的 `ops` 列表不再二次全表查询。
- **Room v11 与依赖硬约束**：`ToolCall`/`AgentStopReason` 均为内存协议模型非 Room 表字段，未改 `AgentRunEntity` 等实体；只改 DAO `@Query` 排序字符串不改 schema。TDD：RED `r5-wK-red` 在未改生产代码上一次拿到 **JVM 9/9 + 设备 2/2 = 11/11 业务断言失败（0 崩溃 0 error）**（JVM：N66 四类参数损坏/类型错均被执行 expected 0 was 1、N67 四类空/空白/纯推理均判 COMPLETED、N68 两调用合并为 1 expected 2 was 1；设备：同毫秒 UUID 逆序与时间回拨导致虚假冲突 `conflicts=1`）。GREEN 中间轮次（JVM seam `toHttpUrl` 调用写法编译失败、T20 初版外部 upsert 拦截超时、T20 夹具误用 http 协议与非最终语义断言）均已在证据 JSON 如实留档；最终在 `src/main` 零改动前提下合并非重叠通过类达到 **14 设备类（95 项）+ 8 JVM 类（82 项）全部通过**，T30 实测全量读取次数 = 1。


## 8.6.2 外部第五轮可靠性审查修复（Wave J：冻结执行上下文与测试可信度，N64 / N65 / N69 及第九节权限一致性）

- **N64 空会话任务固定空根不吸收未来上下文**：`AppContainer.buildScheduledExecutionTurnPlan` 与 `executeScheduledTask` 对持久任务的 `branchLeafId == null` 统一解释为创建时绑定空根（`FIXED_ROOT` 语义），不再回退到执行时的 `conv.currentLeafId`；`buildPlanForSnapshot` 新增默认关闭参数 `forceBranchLeafOverride`（`true` 时即使 `branchLeafOverride == null` 也显式覆盖 `chat.currentLeafId = null`），`buildScheduledExecutionTurnPlan` 传 `forceBranchLeafOverride = true`，执行计划 `selected` 与模型请求不含后续新增消息/附件且新用户消息 `parentId` 为 null；普通 `buildPlanForSnapshot` 调用默认行为完全不变。
- **N65 消除空断言测试与检查点附件漏选/混入**：
  - 重写 `V87WaveFSeamGuardsTest`：三个附件全部写入真实磁盘文件、`localPath` 非空，断言快照投影与执行投影 `selectedFiles` 都精确等于 `setOf("A.pdf","C.pdf")` 且大小恰为 2、`selectedAttachmentIds == setOf("attA","attC")`、逐文件字节数组完全相等（在旧代码上实测拿到非空精确断言失败 `expected:<[A.pdf, C.pdf]> but was:<[]>`，证明若 `selectedFiles` 退化为空集测试必失败，消除 vacuous pass）。
  - 生产端 `SendSnapshotManager.createFromPlan` 在生成附件清单前统一应用 `withCheckpointAttachmentSelection(db)`（幂等，已调过的入口结果不变），使检查点选中的旧消息附件即使不在当前可见历史窗口内也会冻结进快照 `attachmentManifestJson`，后续 `buildPlanForSnapshot` 的 `allowedAttachmentIds` 交集不再把它们滤掉。
  - `TurnPlan.selectedFiles` 在存在显式检查点选择（`selectedAttachmentIds != null`）时以检查点选中 ID 决定历史消息附件（当前新提问的草稿附件仍保留），不再用 OR 把检查点明确排除的 B.pdf 因原消息仍在可见历史而混入（实测旧代码混入报 `expected:<[A.pdf, C.pdf]> but was:<[A.pdf, B.pdf, C.pdf]>`）。持久任务执行计划构造对 `selectedFiles` 本地文件做存在性核对，缺失时抛明确附件缺失原因，`executeScheduledTask` 捕获返回 `RESULT_UNKNOWN` 且不启动模型运行。
- **N69 远程文件 ID 绑定内容哈希**：`RemoteFileScopeRegistry`（SharedPreferences 存储，不在 Room 内）`record`/`canReuse` 增加可选 `contentSha256`（旧签名默认参数兼容）；存储值改为 `scopeTag|contentSha256`。`TaskCoordinator` 在复用判定前在 `Dispatchers.IO` 对 `plan.selectedFiles` 流式计算本地文件 SHA-256 缓存，只有 scope 与内容哈希都一致才 `canReuse`，重新上传后以新内容哈希记录。实测旧代码 `FIRST`（5 字节）改 `OTHER`（5 字节）后第二轮直接复用旧 `file_remote_1` 只上传 1 次（RED `expected:<2> but was:<1>`），修复后等长异内容触发重新上传 2 次且请求使用新 `file_remote_2`。
- **第九节持久任务权限模式单次冻结 + T19/T20**：`enqueueCurrentDraftToPersistentSchedule` 开始时单次捕获 `capturedMode`（与 `modeStorageKey` 同源）、`thinkingForTask`、服务商与 `policyRev0`，快照与任务行一律用同一 `capturedMode`；复制附件后若在事务内检测到权限模式、激活服务商或策略 revision 变化，快照落 `PAUSED`（写明冻结与暂停原因）且任务保持 `PENDING_CONFIRM`。`executeScheduledTask` 在任务等待期间检测到当前激活服务商 `activeProfile.id` 与任务绑定 `providerProfileId` 不一致时，将任务保持 `PENDING_CONFIRM`、快照暂停并返回 `RESULT_UNKNOWN`（未发起任何模型请求，需用户切回或使用重新绑定后再确认）。
- **Room v11 与依赖硬约束**：`BranchBindingMode` 语义由任务绑定值与 `forceBranchLeafOverride`（默认参数）实现，未给 `scheduled_tasks` 或 `send_snapshots` 加 `bindingMode`/`sourceDraftId` 列；`RemoteFileScopeRegistry` 用 SharedPreferences 不加表。RED：`V87WaveFSeamGuardsTest`（重写后 1/1 断言失败）与 `V87WaveJFrozenContextRedTest`（4 项中 N64、N65 CTX-01/02、N69 共 3 项业务断言失败；CTX-04 项在基线已被前置拦截通过，保留作回归守卫如实记录），首轮 `r5-wJ-red` 因测试源 N69 `finally` 中 `c`/`container` 变量名笔误编译失败（未运行测试，生产未改），`r5-wJ-red2` 干净执行。


## 8.6.2 外部第五轮可靠性审查修复（Wave I：失败草稿与发送队列一致性，N60 / N61 / N62 / N63）

- **N60 失败重试附件保护与环境冻结**：`retryFailedDraft` 在重试前用 `deserializeStagedDetailed` 检查 `corrupt` / `missingNames` / 实际磁盘文件存在性；任一附件缺失或清单损坏时拒绝静默丢附件重试、保留原失败草稿并给出明确提示（不建快照、不写队列）。`ChatScreen` 失败卡片显示缺失项数警示并提供「恢复草稿」「重试入队」「确认仅发可读项」（仅在有缺失且有可读项时显示）「删除」入口；`retryFailedDraftAllowMissing` 供用户明确确认后仅发送可读副本。重试与普通入队统一走 `copyForQueue` 复制附件到 `queued-drafts/<批次>`，复制后核对服务商/baseUrl/权限模式/凭据/策略版本未变化（变化则清理未入队暂存并保留草稿提示重确认）。重试入队快照默认 `PAUSED`（附原因说明），不再未经二次确认自动发出；补全复制后清理原缓存队列附件仍可读。
- **N61 重试幂等与事务原子认领**：`retryFailedDraft` 同时加 ViewModel 内存键锁（防双击并发进入）与数据库层原子认领——在单个 `database.withTransaction` 内重新读取失败草稿是否存在（存在才 `insertPreparedQueuedSnapshotInTx` 写入快照+队列行并 `draftStore.clear(key)` 删来源草稿，三者同事务提交或回滚）。任何中途失败（含删除草稿时 IO 异常）整事务回滚，绝不会残留半提交队列导致二次重试重复入队；跨 ViewModel 实例并发也仅 1 个快照。`SendSnapshotManager.createQueuedSnapshot` 拆分为 `prepareQueuedSnapshotEntity` 与 `insertPreparedQueuedSnapshotInTx` 并支持可选 `snapshotIdOverride`，全部既有调用默认参数不变。
- **N62 恢复先保存目标再删来源**：`restoreFailedDraft` 改为先在 `NonCancellable` 中将原草稿正文与附件持久写入当前会话正常草稿行（`draftSaveMutex` 保护），再清理失败来源键；随后仅在输入框版本 `composerRevision` 未变且仍为空时回填输入框（因此输入框出现 A 时来源早已安全转移），若恢复完成期间用户输入了新内容则绝不覆盖新输入并把 A 重新保留进失败列表。任何阶段取消都保证 A 至少存在于持久草稿、失败记录或输入框之一。
- **N63 纯文本提交后取消精确判重**：`enqueueDraft` 预分配队列批次 `dirId` 同时作为快照主键（`snapshotIdOverride = dirId`），`findCommittedQueueSnapshotId` 改为按主键 `id = dirId` 精确查询（保留旧 manifest LIKE 兼容兜底），不再依赖 `attachmentManifestJson` 是否含目录名；纯文本 `[]` 附件清单在事务提交后取消也能准确识别为已提交，保留队列文件且不重复写失败草稿。
- **Room v11 与依赖硬约束**：全部复用 `send_snapshots` 主键、`queued_sends` 与 `persistent_drafts` 现有表列和 `withTransaction`，未加表/列/索引（审查建议的新增 `sourceDraftId` 列改由事务内原子认领实现，语义等价且不升 schema）；零新增依赖。TDD：现有 API RED `V87WaveIDraftQueueRedTest` 在未改生产代码上 **9/9 业务断言失败、0 崩溃**（`phaseB-r5-wI-red` 首轮即干净 RED：含纯文本取消重复、缺 1/全部附件与损坏 JSON 静默发送、重试未复制导致缓存清理后丢文件、并发 20 次产生 20 快照 expected 1 was 20、删除草稿失败重试产生 2 快照 expected 1 was 2、输入新内容与退出取消两种恢复丢草稿窗口）。


## 8.6.2 外部第五轮可靠性审查修复（Wave H：迁移完整性与故障恢复，N58 / N59）

- **N58 数据库提交后异常绝不回滚文件**：`restoreFullMigration` 将 `targetDb.withTransaction` 与提交后回调 `onDatabaseCommitted()` 彻底拆开——`withTransaction` 内部失败（含提交前钩子 `beforeDbCommitHookForTest` 与取消）照旧回滚外部附件与未改工作区文件；而 `withTransaction` 成功返回后调用 `onDatabaseCommitted` 若抛异常（如写已提交标记磁盘满）或取消，一律返回 `FullMigrationStatus.NEEDS_REPAIR`（新增状态值）、`databaseAndWorkspaceRestored = true` 并保留全部数据库行、工作区文件与外部附件，文案明确提示「数据库已提交、数据完整保留、请勿重复导入」，绝不出现「数据库 0 行残留」误报。外层 `restoreFullMigrationToDefaultWorkspace` 的失败分支与取消/异常分支统一走 `settleAfterOuterFailure` 按提交探针决策，已提交时绝不把旧工作区切回覆盖新数据。
- **N59 先写标记再移动目录与三态启动恢复**：调整顺序为「读取包元数据与工作区 SHA → 写 `PREPARED` 标记（含计划备份目录名、`migrationId`、`expectedPks` 主键样本）→ 移动/清理原默认工作区 → 更新 `WORKSPACE_MOVED` 标记 → 导入恢复」，首次写标记失败直接在移动前中止并保留原目录（tmp+rename 原子写）；启动恢复区分「`PREPARED` 但尚未移动」（无备份目录且无包内文件落位时不碰原目录，只清标记）与已移动现场。新增 `DbCommitProbe`（`COMMITTED` / `NOT_COMMITTED` / `UNKNOWN`）：通过包内 `conversations`/`messages`/`attachments` 主键精确计数判断事务是否提交，数据库查询异常归入 `UNKNOWN` 保留现场不删任何文件/标记/备份；`bk.renameTo(defaultWs)` 检查返回值，回滚未完成时保留标记与备份供下次启动重试；损坏 JSON 标记作为现场证据保留不自动删除。`AppContainer` 启动恢复改接 `recoverInterruptedDefaultWorkspaceWithProbe` + `probeMigrationCommitState`。
- **Room v11 与依赖硬约束**：未加表/列/索引，`DbCommitProbe` 为纯 Kotlin 枚举，`migrationId`/`expectedPks` 存于文件系统 JSON 标记；新增故障注入钩子 `beforePendingMarkerWriteHookForTest`、`afterPreparedMarkerHookForTest`、`afterWorkspaceMovedHookForTest`、`renameWorkspaceForRecoveryForTest`（正式默认 null）。TDD：现有 API RED `V87WaveHExistingApiRedTest` 在未改生产代码上 5/5 业务断言失败（`phaseB-r5-wH-red2`，首轮 `r5-wH-red` 测试源漏 `suspend` 编译失败已留档），GREEN 覆盖 MIG-01～MIG-07 / T01～T06 场景与既有迁移回滚测试。


## 8.6.2 第四轮干净全量首轮捕获回归修复（N39 目标 filesDir 尚未创建边界）

- **问题（全量回归实证）**：第四轮第一轮干净全量（代码提交 `b00d431c`）中 92 个测试类首轮 91 类一次通过，唯一未通过类 `V87WaveCGreenGuardsTest` 的 `externalResultFieldsAndPartialPreferenceFailureKeepActivatedWorkspaceAndAttachments` 在独立 `pm clear` 复跑仍失败：`FileNotFoundException: .../devB/files/.dalyoko-full-mig-pending.json.tmp: open failed: ENOENT`。根因是 Wave G 新增的 N39 迁移标记写入前未创建目标 `targetFilesDir`（全新模拟设备 `files/` 目录在磁盘上尚不存在时写标记即抛 `ENOENT`）；Wave G 定向测试因预先写入旧 `workspace/old.txt` 顺带创建了父目录而未覆盖该裸目录路径。
- **修复**：`restoreFullMigrationToDefaultWorkspace` 在 `nonEmptyTablesForMigration` 空库校验通过之后、移动默认工作区之前创建 `canonFilesDir`（非空目标拒绝时磁盘仍零改动），并在 `writePendingMarker` 内兜底确保标记父目录存在。新增常驻 seam 测试 `n39FreshNonExistentTargetFilesDirCreatesParentsAndRestoresCleanly` 覆盖「目标 `filesDir` 完全不存在时完整恢复（含附件重映射）」与「同一裸目录在数据库提交前取消时原样传播 `CancellationException` 且不残留标记/新文件/备份目录」。Room v11 表/列/索引与 `AppDatabase.kt` 零改动。

## 8.6.2 外部第四轮可靠性审查 N36–N57 修复（Wave G：插话确认、迁移取消恢复与文档称呼）

- **N53 未送达插话首写即 PAUSED**：`TaskCoordinator` 正常结束残留插话与 `finally` 剩余插话两处落队都直接在 `createQueuedSnapshot` 内传入 `initialStatus = SendSnapshotStatuses.PAUSED` 与 `pauseReasonOverride`（`createQueuedSnapshot` 内部同一事务同时写 `PAUSED` 快照与 `queued_sends` 行），去掉随后单独的 `markPaused`，消除 `QUEUED → PAUSED` 之间的自动调度窗口。去掉静默 `runCatching`：写入失败时记录 `STEER_PRESERVE_FAILED` 运行步骤并把未送达插话原文片段写入用户可见错误提示/步骤详情。数据库级触发器测试强制要求 INSERT 时 `status='PAUSED'`：旧代码插入 `QUEUED` 被触发器拒绝且异常被吞导致插话整行丢失（RED），修复后单事务落 PAUSED 与队列行且不自动发模型。
- **N52 插话取出后未持久化窗口保护**：`SteerInbox` 新增未确认跟踪 `unacked`（多重集语义，允许相同正文多条）——`receive()`/`drain()` 从 `items` 取出时移入 `unacked` 而非直接丢弃；新增 `acknowledge(texts)` 仅在插话持久化成功后调用（`AgentEngine.emitSteer` 在 `emit/onMessage` 落库后 ack，队列恢复落队成功后 ack）、`returnUnackedToFront(text)` 把取回未处理的插话无损退回队列不重复计数；`closeAndDrain()` 一并原子回收 `unacked` 与 `items`。取消发生在 `modelDeferred.cancelAndJoin()` 窗口（插话已从收件箱取出但 `emitSteer` 尚未执行）时，停止后仍能从 `unacked` 回收并写入 PAUSED 队列且不自动发模型。正常返回 `leftoverSteers` 落库后 ack 保证 `finally` 的 `closeAndDrain` 不会重复入队。
- **N39 默认工作区取消回滚与断电启动恢复**：`restoreFullMigration` 新增可选 `onDatabaseCommitted` 回调（默认空实现兼容全部既有调用）。`restoreFullMigrationToDefaultWorkspace` 在移动旧默认工作区后备份目录并写持久化迁移标记 `.dalyoko-full-mig-pending.json`（含备份目录名、`hadEmptyWs`、工作区清单 SHA 映射、`dbCommitted` 标志，tmp+rename 原子更新）；数据库事务提交回调立即把标记更新为 `dbCommitted=true`。取消/异常时（`NonCancellable`）仅当数据库尚未提交才恢复原默认工作区并清理未提交的恢复文件与临时备份目录；**数据库已提交则绝不切回旧工作区**以免库与文件错配，只清理标记。突然断电/进程被杀（不执行任何 finally/catch）遗留标记时，`AppContainer` 启动恢复 `recovered` 最前段调用 `recoverInterruptedDefaultWorkspaceIfNeeded`：按持久化 `dbCommitted` 标志或实时库非空检查决定「未提交则按 SHA 只删本次恢复未改文件并把旧工作区备份移回默认目录」或「已提交则保留新工作区」，完成后删除标记（标记文件名做安全名校验防路径越界）。
- **N57 文档称呼正式化**：`CHANGELOG.md` 中原本的内部审查简称统一改为「外部第三轮可靠性审查」；`README.md` 与 `docs/reports/` 验收文档在最终冻结生成时同步使用正式工程表述并断言不含内部称呼。

## 8.6.2 外部第四轮可靠性审查 N36–N57 修复（Wave F：持久任务与执行一致性）

- **N46 新聊天第一条持久任务建会话（方案 A）**：`enqueueCurrentDraftToPersistentSchedule` 把「确保会话行存在 + 快照 + 持久任务 + 任务预算池」放进同一 `database.withTransaction`：会话行不存在时先创建 `ConversationEntity`（标题取正文前 30 字、初始 `currentLeafId` 为 null）并参与 `planTurn`，任务 `branchLeafId` 与快照 `expectedLeaf` 均取该会话行 `currentLeafId`；创建快照传 `ensureBudgetPool = false` 避免在创建期额外生成无用 `task:user:*` 池（只建 `task:scheduled:<taskId>` 真实池）。实测旧代码新聊天任务创建成功但 `conversations` 无行、执行时报「任务所属会话已不存在」（RED），修复后离线 demo 下任务真实执行 `COMPLETED` 并产出助手回答。
- **N47 固定分支持久任务准入**：`TurnPlan` 新增 `fixedBranchAnchor: Boolean = false` 字段（纯 Kotlin 数据类不进 Room schema），`SendSnapshotManager.validate`/`admit` 新增默认参数 `fixedBranchAnchor`（`admitForExecution` 直接读 `plan.fixedBranchAnchor` 使 `TaskCoordinator.execute` 二次准入自动遵循）。固定分支模式**不关闭分支校验**：仍校验会话存在、绑定节点存在且属于该会话、快照 `expectedLeaf` 与任务绑定一致，但不再要求 `conv.currentLeafId == snap.expectedLeaf`，也不因浏览叶变化重写固定分支锚点。`executeScheduledTask` 走 `admit(..., fixedBranchAnchor = true)` 且执行计划 `fixedBranchAnchor = true` + `preserveBrowserLeaf = true`。普通聊天队列默认参数不变仍按浏览锚点校验。实测外部审查指出的「绑定 A、浏览 B、重绑成功、执行仍报 `分支锚点已变化`」反例在旧代码 RED，修复后离线执行 `COMPLETED`、用户浏览位置仍为 B、结果接入 A 分支链且不包含 B 分支节点。
- **N48 持久任务快照不进普通聊天队列**：`ChatQueueDrainer.recoverOrphanAdmittedSnapshots` 在恢复前查询 `SELECT snapshotId FROM scheduled_tasks WHERE snapshotId IS NOT NULL` 建立归属集合，属于持久化任务的 `ADMITTED` 快照直接跳过（不插入 `queued_sends`、不篡改其快照状态），交由 `PersistentTaskScheduler.recoverOnStartup` 独立恢复为 `RESULT_REVIEW` 等正确任务状态，避免两个页面引用同一快照。实测旧代码恢复后多出 `QueuedSendEntity`（RED），修复后队列行为空且任务为 `RESULT_REVIEW`。
- **N54 消除重绑垃圾预算池**：`createFromPlan` 新增可选参数 `ensureBudgetPool: Boolean = true`，`updateFromPlan` 构造临时对比行 `fresh` 时传 `ensureBudgetPool = false`（不再因临时新 `user.id` 产生 `task:user:UUID` 垃圾池，更新后临时快照行删除逻辑保留），`buildPlanForSnapshot` 支持 `budgetPoolKeyOverride` 使持久任务重绑预估与执行统一使用 `task:scheduled:<taskId>`。实测旧代码重绑 100 次预算池从 2 涨到 102（RED），修复后总数不变。
- **N55 统一持久任务执行投影**：`AppContainer` 抽出共享 `internal suspend fun buildScheduledExecutionTurnPlan(...)`，`executeScheduledTask` 与 seam 测试调用同一入口：有快照时直接复用 `buildPlanForSnapshot(snap, branchLeafOverride = targetBranchLeaf, budgetPoolKeyOverride = "task:scheduled:<id>")`（统一 `historyLimit`、`includeFiles`、检查点附件选择 `withCheckpointAttachmentSelection` 与试做来源上下文 `withTrialOriginContext`），再叠加任务 `toolWhitelist`、`preserveBrowserLeaf`、`fixedBranchAnchor`、稳定预算池键；无快照旧任务保留兼容 `planTurn` 回退。测试核对检查点排除附件（A、C 入选、B 排除）与快照/执行投影完全一致。
- **测试纪律与 Room v11**：`TurnPlan` 非 Room 实体，全部 `@Entity`/`@Database` 文件、`build.gradle.kts` 与 `DALYOKO_DATABASE_VERSION = 11` 零改动。RED 在未改生产代码上 4/4 业务断言失败（`phaseB-wF-red`）；GREEN 首轮跑 `wF-green` 仅因生产字符串转义笔误编译失败（已修）、`wF-green2` 中 N54 池总数断言已过仅自加的 `maxRequests=5` 夹具假设与设置刷新值（40）不符，修正该句测试断言（生产代码未再改）后 `wF-green3` **16 设备类 91 项 + 3 JVM 类 12 项 `--expect-pass` 全部通过**（原始运行分别留档并如实说明）。


## 8.6.2 外部第四轮可靠性审查 N36–N57 修复（Wave E：草稿与排队取消一致性）

- **N43 多条独立失败草稿互不覆盖**：每次入队失败都持久化为独立记录——首个空位用 `"$key#failed_enqueue"`（兼容既有读取契约），其后每次用 `"$key#failed_enqueue:<uuid>"` 新键；在 `database.withTransaction` 内「先查存在再写」原子占坑，任何新失败都**绝不覆盖或清空**已有失败草稿（未动输入框回填恢复也不再清除失败键）。实测旧代码交替「留白/输入新文」连续 10 次入队失败只留 1 行（RED `expected:<10> but was:<1>`），修复后 10 行齐全且 10 段正文全部独立存在。
- **N42 聊天页失败草稿恢复入口**：`ChatViewModel` 提供 `failedDrafts` 列表状态与 `refreshFailedDrafts()`、`restoreFailedDraft(key)`、`retryFailedDraft(key)`、`deleteFailedDraft(key)`（`restoreFailedDraftToComposer()` 保留兼容）；`ChatScreen` 输入框上方新增「未入队草稿」卡片，含内容预览、「查看内容/收起」「恢复草稿」「重试入队」「删除」。规则：输入框非空时恢复拒绝直接覆盖并提示可单独重试；重试入队只有快照和队列记录真实写入成功后才删除该失败键，重试失败原记录完整保留。`V87WaveEUiRedTest` 真实渲染 `ChatScreen` RED（旧界面无「恢复草稿」按钮）→ GREEN（点击后正文进输入框、失败记录清除、卡片消失）。
- **N44 删会话清干净失败草稿并防异步复活**：`HarnessRepository.deleteConversation` 删除 `persistent_drafts` 同时覆盖 `conversationId`、`new:$conversationId` 及两者的 `#failed_enqueue%` 前缀键，候选清理附件也纳入被删失败草稿的 `stagedJson` 路径；并在仓库层维护进程级删除墓碑集合。`ChatViewModel` 自动保存草稿、`flushDraftToDisk` 与失败草稿异步落盘全部在写库前/事务内检查墓碑与 `deleted` 标志，删除会话后迟到的异步保存绝不会把草稿写回数据库（隐私不残留）。
- **N45 异步草稿加载按编辑版本整体判断**：新增输入框编辑版本号 `composerRevision`（`draft`/`staged` 的 `value` 赋值即递增——用户输入后又删空也算编辑）；启动异步加载前记版本，加载回来时版本未变才整体恢复正文与附件，版本已变则**完全不改动当前输入框**，把读到的旧草稿作为独立记录放入未入队草稿列表并提示手动恢复。实测用 DAO 门闩阻塞加载期间输入新正文（旧代码混入旧附件 RED）与「输入再删空」（旧代码回填旧正文 RED），修复后均不混入、不覆盖。
- **N49 等互斥锁期间取消也保留草稿**：`enqueueDraft` 的 `try/catch` 移到 `enqueueMutex.withLock` **外层**，等待锁阶段被取消同样进入统一保留处理。测试用反射持有 `enqueueMutex` 让 A、B 两协程都卡在锁入口后取消 `viewModelScope`：旧代码 A、B 正文与草稿双双消失（RED），修复后 A、B 各自可恢复。
- **N50 队列事务提交后取消不误删附件、不重复回填**：`handleFailedEnqueueOutcome` 在应用级作用域先查库确认该批次（`send_snapshots` 引用 `queued-drafts/<dirId>` 路径）是否已持久化——已提交则**保留队列附件文件且不重复写失败草稿/不重复回填输入框**；确认未提交才删除临时暂存目录并保存独立失败草稿；查询失败（未知态）保守保留文件不删。composer 恢复先于 `localError` 赋值完成（保证未动输入框时观察到 `localError` 即已恢复，兼容 Wave A 断言）。用 `afterCreateQueuedSnapshotCommitHookForTest` 精确在事务提交后注入 `viewModelScope.cancel()` 验证队列附件原文件仍在、无重复失败记录（钩子测试轨，测试后 hook 清空）。
- **Room v11**：全部复用 `persistent_drafts` 现有表列（字符串主键存草稿键）与 `withTransaction`/`@Query` 查询，未加表/列/索引，实体与 `AppDatabase.kt`、`build.gradle.kts` 零改动，零新增 Gradle 依赖。TDD 证据：`phaseB-wE-red2`（6/6 业务断言失败、0 崩溃）→ `phaseB-wE-green`（16 设备类 93 项 + 2 JVM 类 7 项 `--expect-pass` 首轮一次全过，含 3 项 N50/动作/墓碑守卫 seam 测试）。


## 8.6.2 外部第四轮可靠性审查 N36–N57 修复（Wave D：迁移备份与文件引用）

- **N36 主线程 I/O 风险**：`writeFileToUriShaVerified` 整体放入 `withContext(Dispatchers.IO)`（含 `openOutput`/`openInput` 流打开），复制源文件流式写出时同步计算源 SHA-256（省去一轮完整源文件预读，读取量由 3 次降为 2 次）；导出 UI 分阶段显示「正在生成…」与「正在写入并回读校验…」。实测未改代码时 `Dispatchers.Main` 调用触发 13 次主线程文件 I/O（RED），修复后 0 次并开启 `StrictMode` 复核通过。
- **N37 缺失统计透出到全部界面**：新增纯格式化函数 `formatFullMigrationExportStatus`/`formatFullMigrationVerifyStatus`/`formatFullMigrationRestoreStatus`（在 `BackupTransferSupport.kt`），完整迁移导出（区分内容缺失警告与写入回读失败）、导入预检、临时空库演练、正式恢复四处 UI 统一调用，展示外部附件原文件数、有效缺失数和缺失文件名示例，旧包警告同步透出；`FullMigrationResult` 追加带默认值字段 `missingExternalNames` 与 `legacyFormatWarning`。
- **N38 已正常清理暂存不误报缺失**：共享 `scanRowLocalPaths` 提取函数按快照状态区分——`send_snapshots` 在 `CONSUMED`/`CANCELLED` 终态时其清单路径只纳入全量来源映射（若文件尚在仍打包重映射），**不再计入 `externalMissingCount` 活跃缺失警告**；`QUEUED`/`PAUSED`/`ADMITTED`/`PREPARED` 与 `attachments`/`scheduled_tasks`/`persistent_drafts` 正常计入。实测旧代码 `CONSUMED` 已清理暂存 + 1 处活跃缺失报 `2`（RED `expected:<1> but was:<2>`），修复后精确为 `1`。
- **N40 格式版本与旧包提示**：新导出清单 `formatVersion = 2`（`roomDbVersion` 仍 11）并声明 `features = ["workspace","preferences","external_attachments"]`；仅接受 `formatVersion` 1 或 2（其他拒绝）。纯 `formatVersion=1` 且无外部附件元数据的旧包仍允许校验恢复（`ok=true`），但预检与恢复 `reason` 明确给出「旧版本创建、未包含完整聊天附件原文件」警告并按数据库活跃本地附件引用估算缺失数填入 `externalMissingCount`（实测旧代码 count=0 无提示 RED）。防绕过：凡带有 `externalFiles` 或 `missingExternalPaths` 元数据的包即使被改标签为 `formatVersion=1` 也强制走严格映射校验。
- **N41 映射与引用完备校验**：`v2`/含外部元数据包逐条强制 `sourcePaths` 非空字符串数组（空数组拒绝——反例一）；同一来源字符串全局唯一归属一个条目，跨条目重复立即拒绝（即使并集仍等于 DB 引用集合也拒绝——反例二后写覆盖）；清单新增 `missingExternalPaths` 数组记录全部未打包来源路径，校验 `externalFiles.sourcePaths ∪ missingExternalPaths` 与数据库实际全部本地附件引用路径集合精确相等（无遗漏引用、无凭空映射——验收 1 反例），且声明的 `externalMissingCount` 必须等于按活跃引用核实的真实缺失数。全部在落盘与数据库事务前完成。
- **N51 引用查询失败禁删**：抽出 `cleanupBatchOnlyIfUnreferenced(batchDir, countTaskRefs, countSnapshotRefs)`（`ReferenceCleanupSupport.kt`）与三态 `BatchCleanupDecision`；两次查询任一抛异常或返回异常光标均判 `KEPT_UNKNOWN` 绝不删除文件，有引用判 `KEPT_REFERENCED`，仅两者均明确返回 0 才 `DELETED_UNREFERENCED`。`ChatViewModel` 持久任务批次清理接入该三态并在 `UNKNOWN` 时给出明确保留提示。五种组合矩阵测试全过（helper/seam 测试轨）。
- **N56 删除会话引用检查改精确哈希集合**：`HarnessRepository.cleanupUnreferencedAttachmentFiles` 不再拼接全库 JSON 大字符串反复 `contains()`，改为解析 `send_snapshots`、`scheduled_tasks` 和新增覆盖的 `persistent_drafts.stagedJson` 中的 `localPath` 并 canonical 化放入 `HashSet`（同时对损坏 JSON 行保留原串兜底防误删）；彻底消除 `file1` 被 `file123` 前缀误保护，且另一会话暂存草稿引用的共享文件不再被误删；删除会话的候选附件路径也补充收集其自身暂存草稿引用文件。TDD RED（10/10 断言失败于 `phaseB-wD-red3`）→ GREEN 16 设备类 86 项 + 2 JVM 类 10 项全过（`phaseB-wD-green4`、`phaseB-wD-green` JVM 段）。


## 8.6.2 外部第三轮可靠性审查 N20–N35 与 R1 修复（Wave C）

- **N21 完整迁移包含工作区外附件原文件并跨设备重映射路径**：`FullMigrationEngine.exportFullMigration` 在数据库一致性事务内收集 `attachments.localPath`、`send_snapshots.attachmentManifestJson`、`scheduled_tasks.attachmentRefsJson`、`persistent_drafts.stagedJson` 引用的本地文件路径；将存在的非符号链接文件按内容寻址去重写入 ZIP `external_files/<rel>` 条目，并在清单 `externalFiles` 声明 `path`/`size`/`sha256`/`sourcePaths`（相对目标 filesDir 路径限定在 `chat-files`、`imports`、`restored-attachments`、`queued-drafts`、`scheduled-drafts` 五个根内，保留 `scheduled-drafts/<batch>` 与目录父子结构以兼容执行守卫）；源端已缺失的本地文件计数写入 `externalMissingCount` 并在导出与恢复结果文案中明确列出；导出前后核对大小/修改时间未变，纳入既有配额计数与一致性中止。校验与恢复复用 `verifyEntriesAgainstZip` 做条目集合精确相等、逐字节 SHA-256 与长度核对（缺文件或等长篡改一律拒绝且目标库/工作区零改动）。恢复时先落盘暂存并二次哈希核对、原子移动就位（目标已有同内容文件则复用、不同内容同名文件绝不覆盖而自动改用非冲突名），再重写上述 4 类表字段中的 `localPath` 字符串后写入数据库事务；数据库失败或取消时同时回滚数据库、工作区文件与本次新建外部附件（外部被改动的文件只保留不删）；`retryFullMigrationPreferences` 仍只重试偏好不触碰文件。新增可选参数 `targetExternalFilesDir`（默认取目标工作区父目录），备份弹窗「临时空库恢复演练」显式传入独立临时目录并在结束清理，不污染真实 `filesDir` 或激活默认工作区。
- **N22 正式恢复激活默认工作区 `filesDir/workspace`**：新增 `restoreFullMigrationToDefaultWorkspace(file, targetDb, targetFilesDir, settingsStore, applyPreferences)`，先把非空现有默认工作区完整改名为 `workspace-pre-migration-backup-<id>` 保留（绝不静默覆盖或混入旧文件，路径记入结果 `previousWorkspaceBackupPath` 并写入提示；空目录则移除），再恢复到真正的 `filesDir/workspace` 并同步迁移外部附件到 `targetFilesDir`；恢复失败且数据库未提交时自动还原旧默认工作区备份；数据库已提交后（含 `PARTIAL_PREFERENCES_FAILED` 部分成功情形）默认工作区保持激活并可用偏好重试补齐偏好。备份弹窗正式恢复按钮改调该入口，不再遗留 `workspace-full-migrated-*` 孤儿目录——Agent 文件工具 `WorkspaceFiles.appWorkspace()`、`FilesScreen` 与下次完整迁移导出 `formalWorkspaceDir` 读取同一默认目录。
- **Room v11 与兼容约束**：未改表/列/索引/schema JSON/数据库版本/Gradle 依赖；既有 5 参数 `restoreFullMigration` 调用签名与严格空目标语义不变（新增参数均有默认值），不含 `externalFiles` 字段的旧包仍可校验恢复。TDD 证据：`V87WaveCExistingApiRedTest` 4 项在未改生产代码上 4/4 业务断言失败（日志 `phaseB-wC-red4`；N21 三项测试源在 RED/GREEN 完全一致，N22 仅恢复入口一行由旧 UI 隔离目录调用替换为新正式入口，完整 SHA-256 与 diff 存于证据 JSON），修复后 4/4 + `V87WaveCGreenGuardsTest` 4/4 全绿；迁移/备份/队列回归与 Room 迁移矩阵合计 18 个设备类 97 项 + 3 个 JVM 类 12 项全部通过（`phaseB-wC-green2`、`phaseB-wC-green-extra`）。


## 8.6.2 外部第三轮可靠性审查 N20–N35 与 R1 修复（Wave B）

- **N25 重启孤儿 ADMITTED 恢复误吞相同消息**：移除按 `draftText` 相等与 `createdAt` 时间猜测已提交的旧兜底；改为凭精确 `RUN_ENV` 中的 `sendSnapshotId` 找到 `agent_runs` 行，并核对该 `userMessageId` 对应的用户消息真实存在于同一会话才标记 `CONSUMED` 并清理队列行，其余一律保留/补回队列行并置 `PAUSED` 等用户确认（绝不自动重发）。实测旧代码两条相同「继续」或「空正文不同附件」会把未提交 B 误判为 `CONSUMED` → 修复后 B 保持 `PAUSED` 且队列行保留、确有运行证据的 A 正常消费。
- **N28 持久任务创建事务与附件清理守卫**：`enqueueCurrentDraftToPersistentSchedule` 将发送快照创建、`persistentTaskScheduler.enqueue` 任务行写入与任务预算池写入放入同一 `database.withTransaction`；失败/取消清理批次目录前查询 `scheduled_tasks` 与 `send_snapshots` 引用计数，仅删除无任何持久化引用的孤立批次，被引用时保留附件并在错误提示中如实说明任务与附件已保留。实测旧代码注入 `task:scheduled:%` 预算池写入 SQLite 触发器失败后残留任务行且附件目录被删 → 修复后 0 残留任务行、批次目录同步清理。
- **N29 任务重新绑定预算真实刷新**：`rebindScheduledTaskSnapshot` 改用 `BudgetDao.updatePool` 更新已存在的预算池 `limitMicros`/`maxRequests`/`updatedAt`（不存在时再 `insertPoolIgnore` 兜底），不再因 `insertPoolIgnore` 忽略冲突而沿用旧上限；预算池历史已用账本占用保持不变。
- **N30 任务重新绑定保持绑定分支**：`buildPlanForSnapshot` 支持 `branchLeafOverride`，重绑按任务 `branchLeafId`（为空时才取当前浏览叶）构造内存分支快照，`snap.expectedLeaf` 与 `task.branchLeafId` 一致；`executeScheduledTask` 在执行前校验任务绑定分支与快照 `expectedLeaf` 一致，不一致返回 `RESULT_UNKNOWN` 且不启动任何模型运行。
- **N31 插话停止不丢失**：`SteerInbox` 新增原子 `closeAndDrain()`（置关闭标志并清空返回剩余条目）；`TaskCoordinator.execute` 的 `NonCancellable` `finally` 在收尾前原子排空收件箱中尚未进入模型调用的插话，复用既有 `STEER_QUEUED` 持久化为 `PAUSED` 快照并入队（不自动扣费/不自动重发，与 `result.leftoverSteers` 互不重叠）。
- **R1 重绑并发状态回写保护**：重绑计划构建前置到事务外，进入 `database.withTransaction` 后重读任务行并校验状态未变化、非 `RUNNING`/`COMPLETED`、`snapshotId` 未变且调度器未激活，任一不满足直接返回 `false` 不做任何写入；快照更新、任务行更新与预算池刷新在同一事务内原子提交。实测旧代码 6/6 轮并发覆盖把 `RUNNING` 写回 `PENDING_CONFIRM` → 修复后 0 轮覆盖。
- **Room v11 约束**：未新增表/列/索引，未改 `app/schemas` 或 `DALYOKO_DATABASE_VERSION`，零新增 Gradle 依赖。TDD 证据：新测试 `V87WaveBExecRedTest` 在未改生产代码上 7/7 业务断言失败（日志 `phaseB-wB-red4`），修复后 7/7 + `V87WaveBGreenGuardsTest` 2/2 首轮全过，另 14 个设备回归类（合计 16 类 88 项）与 8 个 JVM 类（30 项）首轮全过（`phaseB-wB-green`）。


## 8.6.2 外部第三轮可靠性审查 N20–N35 与 R1 修复（Wave A）

- **N20/N34 导入附件存储名碰撞与文件名超字节上限**：磁盘存储名改为基于 zip 条目路径与 CRC/大小的 32 位十六进制哈希纯 ASCII 名称（≤44 字节，彻底杜绝单下划线拼接碰撞与超长中文/Emoji 超 255 字节 ENAMETOOLONG），数据库展示名 `fileName` 原样保留；确定性名称保证同条目多引用共享、REPAIR 幂等不增生文件且 CRC 变化不复用旧内容；复用已有文件前核对长度；导入会话目录名按 UTF-8 字节预算截断不切代理对。TDD 实测旧代码 `a_b`+`c.txt` 与 `a`+`b_c.txt` 同落 `a_b_c.txt` 失败、90 汉字文件名报 `File name too long` 失败 → 修复后全过。
- **N32**：`PRICED` 账本项价格快照为 null/空串/损坏时一律拒绝结算并保持待核对与预留，不再落入 UNPRICED 0 元结算；显式 `UNPRICED` 原契约保留。
  - 全量复验捕获的旧测试夹具契约冲突闭环：对代码提交 `7c25afa1…` 首次执行 83 类全量隔离仪器复验时，首轮 82/83 通过（干净树 JVM 310 项 0 失败、Lint 0 Error），唯一未通过的 `Round3DebugAndEstimatorPerfInstrumentedTest.appContainerStartupRecoveryMovesStaleReservedToReconcilablePendingReview` 独立复跑同样失败；根因是该旧夹具把 `PRICED + priceSnapshotJson=null`（正常 `withAttempt` 不会产生的异常态）当作可按 `UNPRICED` 零元核对断言，与 N32 验收标准直接冲突。保留 N32 防护代码不变（缺快照 `PRICED` 仍留待核对，界面另有手填账单金额 `reconcileConfirmedAmount` 与显式确认零费用 `confirmZeroCostAttempt` 两条人工通道），仅将旧夹具默认改为附带有效价格快照的真实 `PRICED` 行；随后在新提交上重新完整执行干净树无缓存构建与全量仪器复验（不沿用首轮部分通过结果）。
- **N35**：`FileTools.readText` 预览截断回退到最后完整 UTF-8 码点边界，不再产生末尾 U+FFFD 乱码。
- **N27**：`createQueuedSnapshot` 快照写入与队列位置分配/队列行写入放入同一 Room `withTransaction`（不加新索引、Room v11 schema 不变），消除崩溃孤儿 `QUEUED` 快照与并发 `maxPosition` 重号。实测旧代码 16 并发仅 2 个不同 position、SQLite 触发器注入失败留 1 孤儿快照 → 修复后全过。
- **N26**：排队入队失败与协程取消（离开页面）时不再正文/附件分开恢复造成混搭：输入框自提交后未改动则同步整体恢复正文+附件并落盘；用户已输入新内容则完整保留用户新输入，将失败 A 作为独立草稿持久化到 `persistent_drafts` 的独立键并由应用级作用域异步落盘，另提供 `failedDraft` 状态与 `restoreFailedDraftToComposer()` 恢复入口。
- **N23/N33/N24**：抽出顶层可测辅助 `BackupTransferSupport.kt`——临时缓存复制失败/超限/取消自清理半成品文件；第二层与第三层 SAF 导出由仅比字节长度改为源与回读双 SHA-256 摘要一致校验（不支持回读或回读不一致明确提示未通过）；选择新备份文件时立即清理旧已校验引用并释放旧缓存文件（保护偏好重试仍引用的文件不误删）。


## 8.6.2 阶段 B 深度遍历修复（Wave 1 / Wave 2）

- **后端与数据安全（Wave 1）**：修复预算 maxTokens 溢出、递归列目录单目录 200 项截断、主线程删除会话暂存附件清理被 Room 线程断言吞掉、删除会话后草稿行复活、`b64blob:` 正文被跨表 BLOB 列名碰撞误解码、合并/独立副本恢复 pins/refs/trial resultMessageId/sourceConversationId 重映射遗漏、备份导出与目标写入内层 CancellationException 被吞、回读失败保留副本落盘与文案一致、DeepSeek 导入预算退款/哈希防碰撞/原子写入/片段父节点裁切、`sendSnapshotNow` 误停健康运行、`stopTask` 启动窗口漏取消 Job、旧 run 完成覆盖新 run `running`、`permission_mode` 白名单恢复域值校验与 `policyMigratedKey` 同步。TDD 先 RED（新设备类 10/10 失败 + 并发用例独立断言 RED + JVM 溢出/截断 RED）后 GREEN。
- **界面与交互体验（Wave 2）**：修复 RunLedger/SendReview/BudgetChoice 弹窗滚动修饰符顺序与大字号裁切、记忆中心与上下文面板原文预览关闭后无法二次打开、分支对比左侧选择被 token 更新/恢复重置、重命名/筛选/文件目录/账本输入旋转丢失、文档工坊未保存正文恢复与“新建”覆盖确认及取消异常透传、预算账本输入被外部流覆盖、深色主题成功/警告文字对比度达 WCAG AA（≥4.5）、文本链接触控高度提升至 ≥48dp、卡片操作行横向溢出可滚动、API Key 删除 busy 状态 try/finally 保护等。TDD 先 RED（11/11 Compose UI 测试在旧代码失败）后 GREEN（11/11 + 37 项既有 UI 回归通过）。


按 Git 提交记录整理的真实版本变更（`versionName` 自本轮起与源码里程碑对齐，`versionCode` 每次递增）。数据库始终保持 **Room v11 非破坏迁移**（v1–v10 → v11），日常与 V8.4–V8.6.2 加固均**零新增第三方 Gradle 依赖**。

## 8.6.2（versionCode 80620）— 审查复测修复：完整迁移严格校验、部分成功重试与边界算法

针对 2026-12-29 新一轮外部代码审查（N1–N6 及迁移边界/历史待验证项）逐项复现修复（先写失败测试 RED 再修至 GREEN）：

- **N1 完整迁移包表集合与逐表行数严格校验**：`parseAndValidateBundle` 要求清单 `tables` 的键集合与本机当前全部用户表（`userTables`）**完全相等**，缺一表/多一表直接拒绝并列出缺表/多表名；每个表的声明行数必须是非负整数标量且等于该表 `tables/<t>.json` 实际行数（杜绝两表行数一增一减凑总数）；校验 `tables/` 压缩包条目集合与必需表完全一致、行主键列非空且不重复；`workspaceFiles` 数组必填；工作区 `workspace/` 条目集合必须与清单声明完全一致（压缩包多塞未声明文件同样拒绝）。
- **N2 偏好恢复结果三态区分与「仅重试偏好」**：新增 `FullMigrationStatus { COMPLETE, PARTIAL_PREFERENCES_FAILED, FAILED }`。数据库与工作区已提交但白名单偏好写入抛异常或**回读核对不一致**时返回 `PARTIAL_PREFERENCES_FAILED`（`ok=false`，`databaseAndWorkspaceRestored=true`，明确说明库与文件已导入并列出失败键），绝不冒称完整成功；新增 `retryFullMigrationPreferences(file, targetDb, settingsStore)` 与 UI 按钮「仅重试写入白名单偏好（不改动已导入的库与文件）」，重试前完整校验迁移包、重试后回读核对偏好与源一致且不触碰任何表行数。`CancellationException` 在解析、恢复与重试中一律向上传播，绝不吞掉。白名单偏好值在包校验阶段校验类型前缀与取值格式合法。
- **N3 工作区 `.partial-` 前缀用户文件不再被跳过**：`collectFiles` 移除按路径组成部分 `.partial-` 前缀过滤的规则（仅排除当前导出的目标文件与自身 `.partial-<uuid>.tmp` 临时文件），名为 `.partial-notes/a.txt`、`.partial-draft` 的用户文件在工作区包与完整迁移包中均可逐字节备份恢复。
- **N4 旧备份回滚状态准确（不再谎报已恢复）**：`replaceTargetPreservingOld` 检查全部 `rename` 返回值并支持注入 `renameOp` 测试故障，区分返回 `CREATED_NEW` / `REPLACED_OK` 与抛出携带 `ReplaceTargetStatus`（`STAGE_OLD_FAILED` / `REPLACED_ROLLBACK_RESTORED` / `REPLACED_ROLLBACK_FAILED`）的 `BackupReplaceException`。三次改名依次「成功、失败、失败」时保留 `.bak-<uuid>` 旧副本并在错误与外层结果中给出其完整可恢复路径，绝不写「已恢复原备份」；「成功、失败、成功」时恢复原路径字节并报告已恢复；首次暂存失败保持原路径不动并单独标识。
- **N5 分支摘要单次建索引**：`BranchCompare.kt` 抽取 `buildBranchIndex` 与基于只读 `byId` 的 `reconstructBranchPathIndexed`（每条路径独立 `visited` 防环集合），`listLeafSummaries` 只建一次索引、各叶路径不再重复重建 `HashMap`；`compareBranches` 左右路径也共享同一次索引。5,000 叶星形树输入列表迭代建表次数由约 5,001 次降为 **1 次**（行为计数测试断言 == 1）。
- **N6 大段纯增删单段直构与单次顺序拼接回放**：`TrialSegmentCodec.computeSegments` 在中间公共段任一侧为空时直接生成单段并**完全不调用 LCS DP**（100,000 行删到空不再分配 100,001 行 DP 数组）；`applyAllSegments` 对 v2 精确行数组段改为按原坐标升序一次顺序拼接（不再在同一位置反复 `removeAt` 搬移后半段）。同机 JVM 实测（不预设倍数）：10 万行全删的 `applyAllSegments` 由约 501.1 ms 降至约 16.2 ms（本机单次样本），输出逐字节一致且 1 万/5 万/10 万行实测数据落盘 JSON。
- **迁移其他 P1 边界补齐**：
  - 目标空库判定扩展到**所有用户表**（仅允许 `workspaces` 表中系统预置的默认空工作区行 `id=default, name=默认工作区`；恢复事务内先移除该默认行再插入包内 `workspaces` 行使行数与内容精确一致）。残留历史账本行（`usage_ledger_entries`）等非默认行在写任何文件前即被拒并点名表名；用户自建工作区同样拒绝。
  - 数据库失败回滚工作区时**只删除本次恢复且 SHA-256 未被外部改动的文件**，只清理空目录，完整保留恢复期间外部新增（如 `unrelated.txt`）或被外部修改的文件，并在结果与提示中列出实际保留文件，绝不整目录清空误删外部并发写入。
  - 完整导出在数据库事务前记录白名单偏好快照与工作区文件大小/修改时间元数据，写 zip 前后核对文件集合与元数据未变、落盘 `preferences.json` 前核对偏好未变，任一不一致即中止并删除 `.partial`（不动旧目标包）；表数据在短事务内逐行流式写入每表临时 `.json` 暂存文件（堆内只保留单行对象），事务提交后再流式写入 zip，导出结束清理暂存目录。
- **历史「待验证」项定向实测**：重复行/行边界 6 组（`A\nx\nA\n`、`cat\nconcatenate` 首行、`a\n\nb` 空行、文件头插行等）JVM 逐字节回环与撤销通过；`V81AcceptanceAndSearchIntegrationTest`（bug11/12/13/17/18/19/21/22）、`V82FaultInjectionInstrumentedTest`、`TrialV71SafetyInstrumentedTest` 等 8 个历史类全部回归通过；新增实测：跨 3 个 `BudgetGate` 实例共享同一 Room 库同池 100 micros 并发各预留 80 micros 最多放行 1 次；3 MiB（超 CursorWindow 2 MiB、低于 4 MiB 快照上限）二进制采用后撤销前像走磁盘 `before.bin` 回读 SHA-256 校验逐字节恢复；8 MiB（超 4 MiB 上限）明确拒绝无保护采用且基线 SHA-256 不变；`FF FE 41 00` 非法 UTF-8/NUL 按段合入拒绝、原件字节不变。

## 8.6.1（versionCode 80610）— 长期数据保护与 Beta 内测体验加固

面向「独立长期维护、允许用户试用并存放个人数据」的目标，落实外部成熟产品评审中的代码缺口与数据保护改进：

- **三层数据保护体系**（在原有密码加密 `.dalyoko` 聊天备份之外新增两个独立备份格式，不改动 `.dalyoko` G03 校验协议）：
  - 第一层 `.dalyoko` / `.dalyoko.enc`：增加**选择性会话导出 UI**（默认全选，可取消勾选排除敏感会话，底层 `exportBackup(conversationIds=...)` 早已支持，本轮透传并暴露到界面）与概览提醒。
  - 第二层工作区文件备份 `.dalyoko-ws.zip`（`WorkspaceBackupEngine.kt`）：流式 64 KiB 导出工作区目录与逐文件 SHA-256 清单；导出后回读 SHA-256 校验再替换目标；替换时先将旧备份改名 `.bak` 暂存、新文件失败立即恢复 `.bak`（保证「新备份未验证成功前绝不清理最后一份有效旧备份」）；支持 `simulateQuotaBytes` 配额不足测试清理；恢复仅允许到空目录且带 zip-slip 路径包含性校验。
  - 第三层换机完整迁移包 `.dalyoko-full.zip`（`FullMigrationEngine.kt`）：包含 Room 全部用户表（类型精确保留，含 BLOB Base64 封装）、工作区文件与**明确白名单**非敏感 DataStore 偏好（带类型标签编解码），绝不包含 API Key。恢复前全量校验（`roomDbVersion` 匹配、表/列存在性、主键去重、`messages` 同会话 parentId 与无环校验、工作区 SHA-256、偏好白名单）；仅允许恢复到空库空目录；单事务 `defer_foreign_keys` + `PRAGMA foreign_key_check` 校验；提交前把非终态 `agent_runs`→`INTERRUPTED`、非终态 `send_snapshots`→`PAUSED`、非完成 `scheduled_tasks`→`PENDING_CONFIRM`，**确保恢复后绝不自动重跑扣费或改文件**；附带「临时空库恢复演练」按钮不影响当前库。
- **「数据与备份」状态概览**：在备份对话框顶部显示真实会话数、消息数、附件数与 MB 大小、工作区文件数/大小及未纳入聊天备份提示、自上次已验证备份以来新增消息数；提供 `[立即备份] [检查备份] [恢复数据]` 三个快捷入口。
- **当前对话记忆管理中心**（`MemoryCenterDialog.kt`，Room v11 不变）：
  - 聊天页更多菜单与「可编辑上下文」顶部均有「当前对话记忆」入口。
  - 展示本对话累计消息/字数、本次上下文构成参考（有效固定事实、已失效数、摘要条目、有效消息引用、勾选附件数与分段 Token 估算）。
  - 「查看实际发送内容」生成真实 `TurnPlan` 投影（只读，未上传未发送）逐条展示角色、字符数与附件块数。
  - 固定事实逐条展示来源类型（用户确认）、创建时间、来源分支与原文存在状态；支持「编辑」（持久化到 `context_pins`）、「标记失效 / 恢复有效」（按 pin ID 持久化在 DataStore，**同时作用于普通压缩固定块与可编辑压缩/预览输入**）、「查看原文」（只读 peek，不改变 `currentLeafId`）。如实说明失效标记不随备份迁移及重复文本计数口径（不伪造语义矛盾检测）。
- **主动隐私模式 `FLAG_SECURE`**：设置页新增「隐私模式（禁止截屏与最近任务预览）」开关（默认关闭，用户主动开启）；`MainActivity` 实时监听 DataStore 开关动态设置/清除窗口 `FLAG_SECURE`。
- **动态服务商提示与状态区分**（评审 5.2/5.1 后续）：
  - 修复 `ChatScreen` 错误条仍硬编码 `"添加 DeepSeek API 密钥后即可发送。"`：改为按当前 `activeProfile.label` 动态生成（未选密钥且非演示时提示对应服务商名）。
  - `ChatViewModel` 增加 `hasRealApiKey`（纯真实 Key 状态）与 `canSend` 别名，保留 `hasKey` 兼容语义；演示开关变化统一走 `refreshKey()` 同步更新真实 Key 与可发送状态。首屏「生成演示档案」等入口在当前版本本就已始终展示（评审针对旧版 `f2c4b60` 观察到的按钮消失问题此前已修复）。
- **可操作错误指引接入聊天页**（评审 5.4）：`ErrorActionGuide` 补全「模型不可用 / 服务商余额不足」两类并优化全部 10 类文案明确回答三问（发生了什么、数据/费用影响、下一步操作）；聊天页错误区展示原始错误与错误指引说明及对应跳转按钮（设置/换服务商、切换模型、去压缩上下文等）。
- **结果未知重试的费用确认**（评审 6.2）：`ChatViewModel.isLastErrorRetryCostUncertain()` 检查最近失败 run 对应账本是否存在 `RESERVED` 或 `PENDING_REVIEW` 尝试；存在时在点击「重试」前弹出可能重复计费确认框，确认后才重试；费用账本增加「已预留≈预估冻结 / 已结算=已确认 / 待核对=结果未知待确认」术语映射说明。
- **离线长对话语义基准与多策略对照实验**（`LongContextSemanticBenchmark.kt`，纯离线代码，不调用付费 API）：
  - 按评审 4.2 建议 8 维构建精确 **600 题**（基本事实 200、修改 50、否定 50、时间顺序 50、跨章节因果 50、分支独有 100、易混淆实体 50、精确引用 50），紧凑编码支持 1 万 / 10 万 / 50 万 / 110 万字符四档规模（消息条数随规模变化，8 维键位交错分布避免位置偏置）。
  - 实现 5 种上下文策略（仅最近消息 / 单次全局摘要 / 分段摘要 / 分段＋固定事实 / 完整上下文策略）真实组装上下文，配同一固定检索读者（不读标准答案），计算召回、准确率、修订正确率、明确口径的分支泄露率（回答含平行分支禁用值比例）、时间/引用准确率、离线压缩比与 Token 代理量（真实金额标 N/A）、JSON 备份回环准确率差值；多 seed 重复并导出 JSON。
- **负载、覆盖升级与性能实测**：
  - 修正百万字演练因 D02 普通压缩也写检查点元数据导致的旧硬编码 `20` 计数断言（改为源库与恢复库同构断言，逐条映射核对保留）。
  - 新增 ≥1 GiB 低压缩伪随机附件流式导出→校验→独立副本恢复 SHA-256 一致性测试（真实非重复文本压缩比约 1.0）；新增配额不足/中断不毁旧备份、篡改与版本不符拒绝、迁移恢复零自动重跑、启动中断恢复测试。
  - 新增真实 `adb install -r`（不卸载）覆盖安装跨进程数据保留测试、模拟器操作延迟与 100 次分支切换内存（Java 堆与 PSS）测量、`am start -W` 冷/热启动计时测量（实测值如实记录，不伪装达标）。
  - 修复测试跨进程共享 DataStore 状态泄漏问题：全量仪器测试运行器升级为**每类前 `pm clear` 隔离测试包 + 独立 `am instrument` 进程**（绝不清理正式包），并将相关测试 `demoMode=false` 自包含设置补齐。
- **版本与工程**：`versionName` 升至 `"8.6.1"`、`versionCode` 升至 `80610`；补齐 `PRIVACY.md`、`CHANGELOG.md`、`ROADMAP.md`、`CONTRIBUTING.md` 与 `docs/architecture.md`、`docs/backup.md`、`docs/testing.md`、`docs/provider-compatibility.md`、`docs/release.md`。

## 8.6.0（versionCode 80600）— Milestone V8.6 长对话与 DeepSeek 档案续聊

对应 commit `7818c217efe0156a8c77bd1e11c8974d8b6d1b11`：
- D01：检查点勾选附件真正进入后续模型请求 `contentBlocks`、预算与快照重建（100 历史附件仅选 #93/#97 端到端回环验证只有 2 个上传且 SHA-256 一致）；UI 去掉前 8 个附件硬截断并展示来源。
- D02：普通与可编辑压缩统一写检查点元数据并继承工具范围/附件/摘要来源/固定约束；无历史工具限制时不写 `"[]"`（保留显式 `"[]"` 零工具契约，专用不限制哨兵区分）。
- D03：独立副本恢复 `summaryItemsJson.sourceBranchLeafId` 等嵌套引用完整映射且不回退旧 ID。
- D04/D08：只读 `loadSourcePeek` 与显式 `continueFromSourceMessage` 分离；摘要「跳原文(N)」打开全部来源列表（含已删除禁用提示）。
- D05/D06：DeepSeek 导入共享 `analyzeSessionStructure` 结构检查与按会话副本/修复/跳过动作；重复消息 ID 拒绝静默覆盖；未知角色归档隔离不进模型。
- D07：7 状态 400 题离线多状态评测运行器（确定性迭代摘要 + 仅上下文检索读者 + JSON/Room 备份回环）。

## V8.5（versionCode 80302）— Milestone V8.5 可靠性与完整性

对应 commit `c9a9a3a32d4fbfe93820a5c6816c7bf90decf9ca`：
- A02 试做同会话 `parentId` + 来源前缀注入与试做谱系表备份；A08 路径锁 + 哈希 CAS 采用/回滚；A09 统一删除会话数据并保留账本。
- C01–C10 应用级 `ChatQueueDrainer`、FIFO 入队锁、提交确认释放队列行、孤儿 ADMITTED 恢复不自动重发、插话残留持久化 PAUSED 队列、`TRUNCATED` 截断状态与显式确认续跑、草稿键迁移、持久任务中心。
- G01–G03 备份严格校验、冲突保留双方、附件补修与嵌套来源校验。

## V8.4 + V8.3.2 — 发送安全、预算与备份加密

对应 commit `cf66bb3cbe272204cf084ed28f7465c2fc408cd0`：
- V8.3.2 原占位全部真实化：PBKDF2+AES-GCM 加密备份 `.dalyoko.enc` 与目标回读验证、备份健康卡；环境变量可选 Release 签名；欢迎页快捷入口与重试绑定失败 run；版本构建信息；可逆性徽标、停止摘要、脱敏诊断报告与错误指引；确定性 400 题题库生成器。
- V8.4：高风险发送复核卡、队列点击环境捕获与中途变更暂停、持久任务完整发送快照绑定与重绑、试做冻结环境原子基线、权限上限与取交集、只读完整投影预算预估、预算池冻结与逻辑池键、`[BUDGET:CODE]` 结构化错误分类、损坏价格快照保护、缓存分项与对账、USD 汇率显示；CI YAML 模板置于 `ci/android-ci.yml`。

## 451983a — 严格预算上传前拦截与课程公开基线

对应 commit `451983a5e62dcefd2a7ad82b86d325c51f2af765`：A01 严格预算附件上传前 Fail-Fast 拦截（TDD RED→GREEN）、H01–H18 合入、清理内部任务书文档、加入 MIT `LICENSE` 与合成示例 `examples/`、按课程作业要求编写 README。

## 8.3.1 及更早 — 内部里程碑基线

- V8.3.1（`f2c4b60`）：Bug 54–61 修复与百万字高重复率合成演练（5,000 条消息、110 万字、80 分支、200 标记回显）；注意旧 Release `v8.3-room11` 安装包仍是更早构建，不包含其后所有修复。
- V8.3–V8.0：Room v11 非破坏迁移、试做可靠性、回滚快照、审批与预算账本基础。
