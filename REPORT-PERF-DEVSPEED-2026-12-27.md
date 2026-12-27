# DALYOKO 开发迭代提速 + App 运行性能优化报告（2026-12-27）

## 一、结论摘要

本轮按用户要求同时优化了两件事：**我们自己的开发回路**与 **DALYOKO App 运行速度**。所有改动保持 **Room v9**（`AppDatabase.version` 未变、`@Entity`/索引/表结构零改动、`Daos.kt` 仅新增一个 `@Query` 只读查询方法，不触发 schema 变更），零新增 Gradle 依赖、零新增权限、未改 Manifest。本地提交不推送 GitHub，全程离线测试未调用真实 API。

## 二、开发过程提速（已落地并实测 + 写入长期记忆）

1. **一次性持久工具脚本 `devkit.py`**：放在 gitignored 的 `D:\Android\DALYOKO\app\build\dev-tools\devkit.py`（附 `walk_perf.py`），不再往 `D:\Elhsin\qoder` 反复 Write/删除一次性小脚本。提供子命令：
   - `inst --classes A,B,C [--method M] [--no-build]`：一次 Gradle 离线 `assembleDebug + assembleDebugAndroidTest`（**不再给 assemble 任务传会污染任务缓存的 `-Pandroid.testInstrumentationRunnerArguments.class` 参数**）→ `adb install -r` 两个 APK → 查询 `pm list instrumentation` 精确定位 runner → **一次 `am instrument -w -r -e class A,B,C` 逗号分隔批量直跑多个测试类/方法**，自动解析多行 stack、识别 Android `RESULT_OK = -1`（修正了把 `-1` 误判失败的坑），打印失败栈与 `perf` Bundle 基准数据并按真实失败数返回退出码。
   - `count-xml <glob>`：可靠统计全量 XML 用例/失败/错误/跳过数。
   - `db`：`exec-out run-as cat` 把正式库副本拷到本机临时目录只读核对 `user_version` 与表计数，绝不改手机 DB。
2. **定向开发期不再每类一轮 AGP `connectedDebugAndroidTest`**：彻底消除每轮 Gradle 配置/KSP/任务图开销与「删 `androidTest-results` 防 UP-TO-DATE」的往返。只有交付前基线跑一次干净 AGP 全量（隔离与正式分开调用；正式侧 `testDebugUnitTest + lintDebug + assembleDebug` 合并一次离线 Gradle 调用，省一轮配置开销）。
3. **并行批处理工具调用 + 短句状态更新**：独立 Read/Grep/Bash 合并同轮发起，减少过渡话。
4. **长期记忆**：已写入用户级记忆 `feedback-dev-speed-iteration.md` 并加入 `MEMORY.md` 索引（与既有 `feedback-fast-turnaround.md` 配合）。

**实测开发回路耗时对比（同一台模拟器）**：

| 回路方式 | 单轮耗时 | 说明 |
|---|---|---|
| 旧：`connectedDebugAndroidTest -P...class=单类`（带类过滤、删结果目录） | **~81–98 秒/轮**（多类还得串多轮） | 每轮重跑 AGP connected 任务图，逗号分隔类还曾只跑首类 |
| 新：`devkit.py inst`（首次冷编后增量） | 构建 **6.3s** + `am instrument` **8.0s** ≈ **15 秒/轮** | 多类一次批量直跑（6 个类 24 项也仅 43 秒测试时间） |
| 新：单方法/小类改动后重跑 | 构建 **5.9–10.7s** + 测试 **5.7–13.3s** ≈ **12–24 秒/轮** | 支持 `--method` 单方法过滤与 `--no-build` 直接重跑 |

## 三、App 性能瓶颈与优化（附实测前后对比）

以下基准均在 **同一台模拟器**（Pixel 7 API 36，Android 16，x86_64）用隔离包 Room 内存库实测（用例文件 `app/src/androidTest/java/com/example/dalyoko/perf/PerfOptimizationInstrumentedTest.kt`）：

| 指标 | 优化前 | 优化后 | 提升幅度 |
|---|---|---|---|
| `previewEstimate` 在 5,000 条账本记录下的单次耗时 | **77.36 ms** | **1.15 ms** | **约 67 倍提速** |
| `previewEstimate` 每次调用从 Room 全表 `getAll()` 读取的次数（10 次调用统计） | **10 次全表拉取**（每次构造 5,000 个实体再过滤） | **0 次全表拉取**（`fullTableCalls=0`） | 消除 O(N) 行对象分配与 IO |
| 队列取该会话最新 run（8,000 条 run、41 个会话规模） | `observeAll().first().filter` 全表物化 **43.83 ms**（另一轮 34.92 ms） | 新 DAO `getLatestForConversation` **0.47–0.80 ms** | **约 44–93 倍提速** |
| 流式 30 个增量（间隔约 15ms，共 ~450ms）触发的 `TaskState` 流式内容 UI 发射次数 | **30 次**（每 token 1 次） | **8 次**（约 10fps 合并） | **UI 发射/重组减少约 73%**，最终全文逐字一致 |

### 具体修改点（7 个生产文件）

1. **打字输入预算预览减负**（`data/budget/BudgetGate.kt` + `ui/chat/ChatViewModel.kt`）：
   - 痛点：聊天框每敲 1 个字符，`combine(draft, ...)` 无防抖触发一次 `previewEstimate`，而它调用 `store.getAllEntries()` 把整张账本表从 SQLite 拉出来建实体再 filter（`sumOccupiedByDay` 早在扣费路径第 277 行用上了，预览却没用）+ 解码自定义价格规则 JSON + 全量 token 估算。账本越大打字越卡、越费电。
   - 修复：`previewEstimate` 改用已有的 `store.sumOccupiedByDay(day)` SQL 聚合（SQL `CASE WHEN` 与 `InMemoryBudgetStore.occupiedAmount` 口径完全一致，测试断言验证 `remainingDailyMicros` 分毫不差）；`ChatViewModel` 预览 Flow 加 `debounce`（草稿非空 180ms、空草稿 0ms 立即显示）+ `collectLatest` 自动取消过期预览计算。
2. **加入发送队列不再全表拉所有会话 runs**（`data/local/Daos.kt` 的 `AgentRunDao` + `ChatViewModel.enqueueDraft`）：
   - 新增纯查询方法 `@Query("SELECT * FROM agent_runs WHERE conversationId = :conversationId ORDER BY startedAt DESC, id DESC LIMIT 1") suspend fun getLatestForConversation(...)`，利用已有 `conversationId` 索引只取 1 行；替代 `observeAll().first()` 把全 App 所有会话的所有 run 物化成实体再 filter。无索引变更、无迁移，Room 仍 v9。
3. **流式输出 UI 快照节流**（`harness/TaskCoordinator.kt`）：
   - 痛点：旧 `onDelta` 每个网络 SSE token 都执行 `text.toString()` 全量字符串拷贝 + 新建 Map `TaskState` + 广播整个 `tasks` StateFlow → 每个 token 触发 `Timeline` 流式气泡 `remember(source)` 失效 → 整段 `parseMarkdown`、代码高亮 `highlightCode` 重跑、LaTeX WebView `evaluateJavascript` 重渲染未完成公式并闪退到纯文本兜底，同时 `LaunchedEffect(streamingContent.length...)` 每个 token 取消重启滚动协程。
   - 修复：保留 `StringBuilder` 追加与 350ms 节流的 DB 落盘不变，新增每次运行独立的 `lastDeltaUiEmitMs`，UI 快照按 **100ms** 间隔合并发射（每次模型回合首个 token 立即显示，`onMessage` 切换消息时重置计时，完成时照常清空流式预览并落全文）。UI 更新频率封顶约 10fps，长回答不再因每 token 重组而掉帧。
4. **KaTeX / LaTeX 资源加载减负**（`ui/markdown/LatexRenderer.kt`）：
   - `renderer.html` 改为 `MathRendererAssetCache` 进程级缓存读取一次（原每个 WebView 各读一次 assets）；
   - `shouldInterceptRequest` 内的字体路径 `Regex` 原先**每拦截一个字体文件就编译一次 Pattern**（一个公式页拉 10–30 个字体就编译 10–30 次正则），预编译为常量 `KATEX_FONT_PATH_REGEX`；
   - 本地不可变打包资源（JS/CSS/字体）响应头由 `Cache-Control: no-store` 改为 `public, max-age=31536000, immutable`，让多公式 WebView 间共享 HTTP 缓存（本地 `katex.local` 白名单拦截与 403 拦截非白名单逻辑保持不变，安全性不变）；
   - 注意：本轮**未重写数学渲染引擎**（未改成位图或自绘公式，避免破坏既有基线与对齐测试），`LatexAlignmentTest` 全数通过。
5. **行内公式 `inlineContent` 记忆化**（`ui/markdown/MarkdownText.kt`）：
   - `MarkdownInlineText` 的 `inlineContent`（含所有 `InlineTextContent` / `Placeholder` 对象）原先未包 `remember`，每次重组或某条公式尺寸回调都整体重建整段 Map；现用 `remember(content, fontSize, color, density, textCenterDp, mathSizes, mathEngines)` 缓存，减少无关重组时的对象重建。
6. **聊天底部滚动去抖动**（`ui/chat/Timeline.kt` 的 `scrollToAbsoluteBottom`）：
   - 原实现每次调用先 `scrollToItem(itemCount - 1)`（瞬移到末项顶部——长消息瞬间往上跳一屏甚至几千像素），再 `scrollBy(viewportEndOffset + lastItem.size)` 大跳回来；即便已经在绝对底部也照跳。
   - 修复：首帧未布局时正常执行；仅当确认「末项已布局且已不可前滚（真在底部）」时直接返回；末项已组合时直接 `scrollBy` 到底，不再先跳回末项顶部。保持 `TimelineScrollTest` 三项全部通过（含 5,000dp 超高末项精确到底、不劫持用户上翻、手动回到底部）。

## 四、测试与回归记录

- **开发期定向循环（`devkit.py`）**：
  - 未改代码基线运行新性能用例：捕获上述优化前数值；`previewEstimate` 全表调用断言 RED（`expected:<0> but was:<10>`），流式发射次数断言 RED（`emissions=30`）；`latestRun` 查询基准跑出 0.47ms vs 43.83ms。
  - 首次改完跑 6 个类批量回归（24 项）：性能 3 项全过、其他 4 类 21 项全过；`TimelineScrollTest` 3 项因首帧 `canScrollForward` 误判失败 → 立即用新回路定位修正并复测 `TimelineScrollTest` **3/3 通过（一轮 24 秒）**。
- **交付前干净全量（离线、正式与隔离分开）**：
  - 正式一次 Gradle 调用 `:app:testDebugUnitTest :app:lintDebug :app:assembleDebug --offline`（清旧 JVM 结果目录）：**JVM 213 项，0 失败、0 错误、2 跳过**；**Lint 0 Error（40 Warning、1 Hint）**；`assembleDebug` 成功。
  - 单独一次隔离全量 `:app:connectedDebugAndroidTest -PisolatedTest=true --offline`（无类过滤，清旧 `androidTest-results`）：**150 项，0 失败、0 错误、0 跳过**（`147 + 3 = 150`，XML 计数核实）。
  - 随后重跑非隔离 `:app:assembleDebug` 确保正式包路径未被隔离包覆盖，`aapt dump badging` 核实包名 `com.example.dalyoko`。

## 五、正式包安装与走查核对

- 归档 APK：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v7.1-perf-room9.apk`
  - 大小：**24,061,275 字节**
  - SHA-256：**`3a8cdefdf3df333f6fcc4294c9f9f1ccc5e084e866bc4b2cdca780348593780a`**（设备 `base.apk` 哈希与字节数完全一致）
- 仅 `adb install -r` 覆盖安装，未卸载未清数据；安装前后 DB 核对 `user_version = 9`、26 会话、141 消息完全一致。
- 正式包走查（截图在 `app/build/manual/overnight-2026-12-25/perf-2026-12-27/screenshots/`）：
  - 新对话输入文字后预算预览标签正常更新（`预计 ¥0.0111–0.0235 · 任务上限 ¥1.00`）；
  - 离线演示发送消息并观察流式预览与回答生成；随后通过 App 自身「更多操作 → 删除对话 → 删除」清理测试会话；走查后再次核对 DB **精确回到 26 会话、141 消息**，模拟器上仅保留正式包。
- **边界声明**：全部测试与走查在 **x86_64 模拟器**完成，**arm64 物理真机未由代理测试**（真机实际手感提升建议在用户手机上自行感受打字与长回答流式）；未调用真实付费 API，未读密钥或聊天正文；电脑未关机；代码仅本地提交，未 push GitHub。
