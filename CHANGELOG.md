# 更新记录（CHANGELOG）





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
