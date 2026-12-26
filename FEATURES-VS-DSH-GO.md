# DALЁKO（DALYOKO）功能全景与 DSH-GO 对比

更新时间：2026-12-26（V4：多服务商模型接入 + 4 项原生 Agent 能力）
工程根目录：`D:\Android\DALYOKO`
对比对象：**DSH-GO**（开源第三方客户端 `ccch1mneyyy/dsh-go` / `ccch1mneyyy/dsh-Go`，调研基线 HEAD `9a2c6fe`，此前已抓取源码逐文件核对；非 DeepSeek 官方 C 端 App，也不是上游 `@deepseek-ai/dsh` 本体）。

> 说明：本文中的 DSH-GO 特性均来自已核对的源码事实（详见 `app/build/manual/overnight-2026-12-25/REPORT-V2.md` 第 2.1 节）；DALYOKO 特性均对应当前 `app/src/main` 代码并已通过离线测试与模拟器 UI 走查。

---

## 一、两者的本质架构差异（理解所有对比的前提）

| 维度 | DALYOKO（делёко） | DSH-GO |
| :--- | :--- | :--- |
| UI 技术栈 | Kotlin + Jetpack Compose（Material 3）原生 | Flutter / Dart（Riverpod + sqlite3） |
| Agent 核心循环 | **自研纯 Kotlin 原生循环**（`AgentEngine` + `TaskCoordinator` + Room 消息树） | **不自写核心循环**：手机本机用 PRoot/direct 跑 Ubuntu rootfs + Node 24，内嵌上游 `@deepseek-ai/dsh` 的 `ReactLoopAgent`，UI 通过 `127.0.0.1` HTTP/WebSocket 调用 |
| 模型/Agent 后端 | **三类模型 API Provider**：内置 DeepSeek 官方、OpenAI 兼容接口（自定义 HTTPS baseUrl，如 OpenAI/ChatGPT 或兼容中转）、Anthropic Claude Messages API（`/v1/messages`）+ **本地离线演示 Provider**（Agent 循环均为自研纯 Kotlin 循环） | 多后端：**DeepSeek Harness（DSH）**、**Claude Code**（动态加载 `@anthropic-ai/claude-agent-sdk`）、**Codex**（app-server JSON-RPC） |
| 运行时体积与冷启动 | 纯原生单 APK 约 **23 MB**（零新增 Gradle 依赖），冷启动即进原生界面，无 Node/Linux 启动开销 | 需部署/解压 Ubuntu rootfs + Node 24 + DSH `node_modules`（解压后 **640 MB+**），冷启动需拉起本机服务 |
| 本地 Linux 运行时探索 | `phone-engine/` 已完成 **App UID 沙盒内跑通 Node 24 + DSH Web** 的断点 PoC（`ld.so` 包装方案，`127.0.0.1` + token 鉴权）；**该 PoC 属于已验证储备，未并入主 App 产品循环**，实验进程与文件已清理 | 直接把 PRoot/Ubuntu/Node 作为默认核心运行时 |

一句话总结：**DSH-GO 是“手机上的多后端 Agent 宿主壳”（强在完整 Linux/Node 生态与多后端复用）；DALYOKO 是“原生轻量 Agent + 多分支对话树应用”（强在启动体积、原生交互、多分支可视化和离线可用性）。**

---

## 二、DALYOKO 当前全部功能清单

### 1. 对话、模型与流式体验
- **三类模型服务商可自由切换/添加**：内置 DeepSeek 官方 HTTPS API；「设置 → API 设置」可添加多个 **OpenAI 兼容**（自定义 HTTPS baseUrl）与 **Anthropic Claude**（`/v1/messages`）profile。SSE 流式输出取消 90 秒整流总超时（`callTimeout(0)`，保留连接 15s / 读空闲 60s 上限）。
- **严格 HTTPS 与 Key 隔离**：自定义 `baseUrl` 强制 HTTPS（拒绝 `http://`、内嵌账号密码、query/fragment），不改 manifest 明文流量限制；Key 只由用户在 App 输入，经 Keystore AES-GCM 按 profile 独立槽位加密存 SharedPreferences，绝不跨 profile 发送 Key、绝不回填明文或写入日志/异常（错误统一脱敏）。支持按 profile 拉取模型列表、发一条测试消息（30s 超时）、删除服务商连带清 Key。
- **多 Provider 方言细节**：OpenAI 兼容省略非标准 `reasoning_content` 与 `thinking`，按需发 `reasoning_effort`（low/medium/high），兼容不支持 `stream_options` 的服务商自动重试一次及带 `finish_reason` 但无 `[DONE]` 的流收尾；Anthropic 支持 system 拼接、`tool_result`/`tool_use` 块重组、图片 base64 data URI 转 `image` source、thinking budget 与跨事件 `input_json_delta` 拼接。切换服务商时自动切换会话模型与 Key 状态，非 DeepSeek 带图不再被强制改写为 `deepseek-flash`。
- **附件发送**：DeepSeek 支持图片与文档（Files API `text_recognition` 与 `remoteFileId` 缓存）；自定义 OpenAI 兼容 / Anthropic profile 支持图片 base64 直传，非图片文档会在提交前明确提示需切换到 DeepSeek（不留孤儿 user 行）。
- **全程离线测试**：单元测试与装机走查仅使用 MockWebServer、合成 Provider 和离线演示模式，不主动调用任何真实外部模型 API。
- **离线演示模式（免 API Key）**：本地合成思考链、Markdown、KaTeX 公式、表格、代码块与多步工具链流式输出，全程不联网；内置一键生成 **3 组演示分支档案**（含多分支、Token 统计与工具链），可随时清除。

### 2. 非破坏多分支消息树（DALYOKO 传统强项）
- **Room 持久化多叶分支树**：每个节点有父子关系，会话记录 `currentLeafId`（CAS 原子推进）；编辑历史提问、重试/重采样、Steer 分叉、`/compact` 分叉都在原树开新分支，**绝不覆盖或删除旧记录**。
- **气泡内分支切换器 `< n / n >`**、消息下方「从此继续」、编辑保留原消息与原附件。
- **分支图（BranchExplorer）**：可视化展示节点总数、叶分支末端并任意切换活跃叶子。
- **分支对比（BranchCompareSheet / `/compare`）**：选一个或两个叶分支，对比 Prompt / Completion Token、消息数、公共前缀与分叉后差异，LCS 行级红绿 Diff，支持一键切换左/右分支。
- **历史与全文搜索**：支持按标题、正文、思考过程搜索历史对话（最多展示 200 条匹配）。

### 3. 运行中四种输入模式（对标并追平 DSH `SendMode`）
生成中输入栏自动切换为 **四按钮（□ ↳ ⚡ ↑）**，配合 placeholder 提示：
- **排队发送（↑）**：进入下一回合队列（等价 DSH `queue` / `next-turn`），当前回合完成后自动续发。
- **回合内 Steer 插话（↳）**：等价 Codex `TurnInputMode.Steer` / DSH `SendMode.steer`。流式采样中途收到插话时**取消当前采样协程但保留整个 turn Job**，在下一次模型请求前注入合并后的 USER 插话；已流出的 **partial 草稿保留为独立 COMPLETED 节点**，插话作为新 USER 气泡挂在下面继续生成，不消耗额外模型步数配额；回合收尾瞬间到达的迟到插话也会再次排空，若回合恰好结束则自动转队列续发（有 toast 明确提示）。
- **打断并立即发送（⚡）**：停止当前回合、保留已生成 partial 内容，立即用草稿开启新回合（对应 `interrupt`）。
- **停止当前回复（□）**：取消当前回合。**所有未回答的 `toolCallId` 在 `NonCancellable` 中自动补写 `CANCELLED_TOOL_RESULT`**，严格保证 `tool_calls` 与 `role=tool` 配对；取消后可直接在链尾续发新提问（`isContextReadyForUserTurn`）。

### 4. 权限档位、审批与计划模式（Plan Mode）
- **三档权限模式**：`逐次确认（ASK）` / `自动改文件（AUTO_EDIT）` / `计划模式（PLAN）`，顶部权限 chip 一键切换，支持 `/permission ask|auto|plan` 直切。
- **执行层硬门禁（不靠模型自觉）**：
  - `PLAN`：在工具下发层只暴露 `READ_ONLY` 工具 + `exit_plan_mode`，审批层二次硬拦非只读调用。
  - `AUTO_EDIT`：自动放行工作区写工具并写入 `ApprovalEntity`（`decision="AUTO_ALLOW"`, `scope="AUTO_EDIT"`）审计记录，时间线显示“自动放行”徽章；控制类与提问不经自动放行。
  - `ASK`：开启「执行任务」时工具逐个询问；**普通非任务聊天（未开执行任务）不下发任何工具**，保持纯净聊天上下文。
  - 引擎默认策略为 **fail-closed**（未配置审批回调时默认拒绝执行）。
- **细粒度审批卡**：支持「允许本次」「本对话允许此站」（针对 `web_fetch` 域名记忆，scope `SITE:<domain>`）「拒绝」「稍后」（5 分钟后自动拒绝）；审批弹窗持久挂起，可切到「任务记录」页稍后处理；执行命令类工具明确红字警告权限风险。
- **`todo_write` 任务计划卡**：字段兼容 DSH `{todos:[{content,status}]}` 与 Codex `plan/step`；**代码层硬校验最多一个 `in_progress`**（Codex 官方也只在提示词里约束而代码不查）；输入框上方卡片显示 `done/total`、当前任务 `activeForm`，全部完成自动收起为胶囊（`任务计划 · 3/3 全部完成`）；从已落库的 toolResult 恢复，不受流式中断脏数据污染。
- **`exit_plan_mode` 审批退出卡（防陈旧批准）**：模型提交非空实施计划后弹出专用审批卡：「批准并切到自动改文件执行」「批准并切到逐次确认执行」「继续完善计划（留在计划模式）」「稍后处理」。基于 DataStore **`permissionModeRevision` 原子版本号**校验：若挂起期间用户手动改过权限档位，判定 `STALE_PLAN_APPROVAL` 并写审计拒绝执行，卡片锁定批准按钮只留「忽略本次」。批准成功后全局设置、内存档位、审计和当轮可见工具集同步更新。

### 5. 工具系统（13 个静态注册工具 + 运行级 `task` 子代理工具）
所有文件操作限制在应用私有工作区 `filesDir/workspace`（含 canonical 路径逃逸防护）：

| 工具名 | 风险级别 | 功能说明 | 备注 |
| :--- | :--- | :--- | :--- |
| `files_list` | READ_ONLY | 列出工作区目录与文件 | 计划模式可用 |
| `files_read` | READ_ONLY | 读取 UTF-8 文本文件（带大小上限） | 计划模式可用 |
| `files_write` | WRITE | 写入/覆盖工作区文本文件 | 覆盖前审批卡展示真实红绿行级 Diff；自动写前快照可回滚 |
| `files_edit` | WRITE | 按 `oldText`/`newText` 精确局部替换，`replaceAll` 可选多处替换 | **唯一匹配硬校验**；超 64 KiB 截断文件拒绝编辑防覆盖丢内容；自动写前快照可回滚 |
| `todo_write` | READ_ONLY | 更新结构化任务计划 | 见上文 Todo 卡 |
| `exit_plan_mode` | CONTROL | 请求退出计划模式并批准执行计划 | 仅 PLAN 模式可见 |
| `ask_user_question` | CONTROL | 模型向用户发起 1–4 题结构化提问（单选/多选，每题 2–4 选项，可加补充说明） | **任何档位都不自动放行**（PLAN、任务 ASK、任务 AUTO_EDIT 均弹专用卡；非任务 ASK 不可见）；5 分钟超时自动拒绝 |
| `skill_read` | READ_ONLY | 按名称读取本地 `skills/<name>/SKILL.md` 技能正文 | 名称正则硬校验防路径逃逸，只读自动放行 |
| `task`（运行级） | CONTROL | 委派只读探索子代理（独立内存 `AgentEngine` 循环，maxSteps=8） | 子工具白名单仅 `files_list`/`files_read`；全局模型并发 Semaphore(2)；子消息不落 Room、子流式增量不混父气泡；超时 180s 返回结构化超时 JSON |
| `web_fetch` | NETWORK | 抓取 HTTP/HTTPS 网页可读正文 | 支持「本对话允许此站」域名记忆 |
| `terminal_run` | EXECUTE | 在工作区运行 Android shell 命令（`/system/bin/sh`） | **默认关闭**，需在设置中显式开启；每次审批提示风险 |
| `device_open_url` | DEVICE | 调起手机浏览器或已安装 App 打开链接 | 原生 Intent 能力 |
| `device_share_text` | DEVICE | 调起 Android 系统分享面板分享文本 | 原生 Intent 能力 |
| `demo_echo` | READ_ONLY | 原样返回文本、不碰文件与网络 | 测试用，运行时默认过滤不下发 |

- **子代理审批策略**：任务 `AUTO_EDIT` 下 `task` 自动放行并写 `ApprovalEntity("AUTO_ALLOW", scope="READ_ONLY_SUBAGENT")` 审计（因子工具严格只读）；任务 `ASK` 下先弹普通审批卡；PLAN 与非任务聊天不开放。子代理执行写“子代理开始/结束”审计步骤。
- **文件写前快照与按轮回滚（对标 `rewindFiles`）**：Room v4 新增 `file_snapshots` 表（外键级联删除、`(runId, relativePath)` 唯一索引）；`SnapshottingTool` 在审批通过后、执行前用 `insertIgnore` 记录该文件**本轮最初** pre-image（上限 4 MiB）；「任务记录」页显示「回滚文件 (N)」按钮与二次确认弹窗，明确提示仅回滚 `files_write`/`files_edit`（新建文件回滚即删除）、可能覆盖后续轮次改动、`terminal_run` 等外部副作用不回滚。文件 I/O 在 SQLite 事务外执行，成功后事务内标记 `rolledBackAt` 并写 `ROLLBACK` 审计步骤，重复回滚幂等。
- **工作区 `AGENTS.md` 与本地技能体系**：任务模式或 PLAN 模式自动读取工作区根 `AGENTS.md`（≤12,000 字，包 `<workspace-agents-md>`）和 `skills/*/SKILL.md` 目录清单（最多 20 个有效技能，包 `<available-skills>`）注入系统提示；非任务普通聊天仍保持空 system prompt 与空工具集。技能支持 YAML frontmatter（BOM/CRLF/引号/`>` 折叠）解析，正文上限 12,000 字。

### 6. 上下文压缩 `/compact`（本地事务 + 检查点分支 + 原文保留）
- **触发方式**：`/compact`（支持带关注点参数，如 `/compact 保留化学数据`）或菜单「压缩上下文（/compact）」；运行中禁止触发并提示先停止。
- **先剪枝后摘要**：工具结果超 6,000 字保留首尾并插入 `PRUNE_MARKER`；单条普通消息上限 16,000 字；总转录超 12 万字首尾保留省略中段；摘要含 5 个固定小节（目标约束、关键事实数据、已完成产物、未完成计划、文件/公式引用），由无工具单次模型调用生成（离线演示模式用本地合成摘要）。
- **OpenCode 式 `keep` 原文保留 + 显式分支落库**：`<recent-context>` 内按 6,000 字预算从后往前**逐字保留最近的真实用户原文**（自动跳过旧检查点）；检查点写为新根分支的 `rootUser`（含 `原分支末节点 <id8>` 追溯信息）+ `CHECKPOINT_ACK` 两条消息，CAS 校验 `currentLeafId` 后在 SQLite 事务内提交。
- **效果**：后续模型请求只从检查点分支起重放，但**数据库原记录一条不删**，`< 2/2 >` 与分支对比随时一键切回旧分支。弱网/断网（演示模式）均可完成，不依赖远端异步 compaction 接口。
- **上下文占用横幅与可选后台预热**：按最后一条 assistant 消息的 `prompt_tokens`（兼容 `input_tokens`）除以可配置上下文窗口（32K / 64K / 128K / 200K 档位，默认 128K）计算占比；**≥75%** 且非运行/压缩中、非检查点根分支时显示可关闭横幅「上下文已用约 xx%」+「立即压缩」。「自动预热压缩摘要」默认**关闭**，开启后在 ≥70% 且分支 ≥4 条时按 `(leafId, model, profileId)` 去重后台预生成摘要草稿（120s 超时、写缓存前复查 leaf CAS）；手动 `/compact` 无 `focus` 且缓存键完全匹配时复用预热摘要，`<recent-context>` 始终从当前分支现算，`focus` 非空则强制重新生成。压缩摘要统一用 `thinking="off"`（修复了原 `completeOnce` 默认 `"disabled"` 导致 `Unknown thinking mode` 的 bug）并走当前服务商 profile。

### 7. Slash 命令面板（10 个内置命令 + 本地技能命令）
输入 `/` 实时弹出过滤面板（英文前缀 + 中文标签匹配），运行中不弹出（防误触保护）：
`/compact`（压缩上下文）、`/plan`（切换计划模式）、`/permission`（权限档位/参数直切）、`/todo`（整理任务清单）、`/branch`（分支树）、`/compare`（分支对比）、`/export`（导出 Markdown，自动折叠思考过程）、`/demo`（离线演示开关）、`/clear`（新对话，不删历史）、`/help`（命令帮助）。
**技能 Slash 命令**：工作区 `skills/<name>/SKILL.md` 自动追加为「技能 · name」面板项（大小写不敏感匹配，绝不遮蔽内置命令），执行后本地展开为 `<skill name="name">正文</skill>` 纯文本 USER 提示（普通聊天无工具也能用）。

### 8. 工作区文件、任务记录与导入导出
- **工作区文件页（FilesScreen）**：浏览 `filesDir/workspace` 目录、查看文本内容、导入文件到工作区、导出/系统分享文件。
- **任务记录页（TaskScreen）**：查看每次运行/任务的模型、时间、步骤流水（含上传附件、工具执行、插话等步骤）、产出文件链接、审批请求处理、停止运行与跳转对应对话。
- **DeepSeek C 端导出 ZIP 导入**：导入 DeepSeek 官方导出的聊天记录 ZIP 为本地只读档案；安全路径校验拦截 `..` 逃逸条目（Android 16 实测）；**不导入 `user.json`，不修改原始 ZIP**。
- **Markdown 导出**：按当前分支导出 `.md`（折叠思考过程）。

### 9. 渲染与阅读体验
- **离线 KaTeX 公式渲染**：内置 65 个 KaTeX 本地资源（SHA-256 逐一校验通过），无需联网或 WebView 远程加载；行内公式做像素级基线对齐（实测误差 < 3px），支持公式缩放。
- **Markdown 增强**：表格、代码块语法高亮、行内代码、引用、高亮、任务列表（`- [ ]`）、链接、分隔线。
- **Token 用量可视化**：展示 Prompt / Completion / Total / 缓存命中 / 推理 token 明细。
- **滚动与键盘细节**：绝对底部跟随（`scrollToAbsoluteBottom`），用户上翻后不抢滚动、提供回到底部瞬跳；`adjustResize` + `imePadding` 修复了键盘双重顶起与顶栏出屏问题。

### 10. 隐私与安全底线
- 不接统计、广告或第三方崩溃上报；模型网络请求仅发往 DeepSeek 官方 HTTPS 或用户本人自行添加并验证为 HTTPS 的服务商 `baseUrl`（不开放 `http://` 明文流量）。
- 不读取/打印/记录 API key 或聊天正文；未获用户输入前 App 内无 Key 可用；各服务商 Key 独立加密槽位隔离，绝不跨服务商发送。
- 无新增外部 Gradle 依赖；与 DALEKO 主工程完全隔离。

---

## 三、DALYOKO vs DSH-GO 逐项对比表

图例：✅ 完整具备 ｜ 🟡 部分具备 / 语义略有差异 ｜ ❌ 不具备

| 对比项 | DSH-GO | DALYOKO | 评价与差异说明 |
| :--- | :--- | :--- | :--- |
| **安装包与运行时开销** | Flutter UI + Ubuntu rootfs + Node 24 + DSH 依赖树（解压后 **640MB+**） | 纯 Kotlin 原生，APK **22.7 MB**，开箱即用 | **DALYOKO 明显更轻**，冷启动与存储压力小一个数量级 |
| **Agent 后端数量** | 3 后端：DSH、Claude Agent SDK、Codex app-server | 自研 Kotlin 循环接三类模型 API：DeepSeek、OpenAI 兼容（自定义 HTTPS baseUrl）、Anthropic Claude `/v1/messages` + 本地离线演示 | **路线不同、各有侧重**：DSH-GO 复用完整 Coding Agent 产品后端；DALYOKO 模型 API 接入更灵活（可自定义任意 OpenAI 兼容中转/Claude 端点），但 Agent 循环为自研轻量循环 |
| **离线无 Key 可用性** | 需本机 Node/DSH 起来，模型仍需 Key 或已配置后端 | 内置离线演示 Provider + 3 组演示档案，免 Key 免网络体验全流程 | **DALYOKO 更好**：装完即可体验分支、公式、工具审批 |
| **运行中输入模式** | `SendMode { now, steer, queue, interrupt }` | 四模式齐备：发送 / ↳ Steer / ⚡ 打断发送 / ↑ 排队 | **已追平**。DSH-GO 的 steer 主要依赖上游 DSH `PromptMode.steer`；DALYOKO 在自研循环里实现了**流式采样抢占 + partial 草稿落库保留** |
| **插话时 partial 处理与配对** | 上游事件日志追加；Codex `turn/steer` 被拒时降级为排队 | 采样取消保留 turn Job，partial 存为独立 COMPLETED 节点再挂插话 USER；取消时未答 `toolCallId` 自动补齐 CANCELLED 结果 | **DALYOKO 对链完整性的保护非常明确**，且引擎层强制不可见工具拒绝也配对 |
| **权限档位丰富度** | DSH：`read-only / workspace-write / danger-full-access / auto / custom`；Claude：`default / acceptEdits / plan / bypassPermissions`；Codex：`read-only / auto / full-access` × sandbox | 3 档：`逐次确认 ASK` / `自动改文件 AUTO_EDIT` / `计划模式 PLAN` | **DSH-GO 档位更细**（有完全放行/沙箱网络开关/可写根配置）；DALYOKO 刻意不提供 bypass/yolo 全放行档 |
| **Plan 模式硬门禁与退出审批** | Claude/Qwen 风格 `plan` 档；自动审批永不放行 `ExitPlanMode`/`AskUserQuestion` | 工具注册表 + 审批双层硬拦非只读；`exit_plan_mode` 专用审批卡 + **`permissionModeRevision` 防陈旧批准** | **DALYOKO 在防陈旧审批上更严谨**：用户中途改模式会使旧审批自动失效并落审计 |
| **局部编辑与 Diff 预览** | 上游 Edit 工具 + `diff_view.dart`（LCS，超 400×400 行退化整段） | `files_edit`（唯一匹配/64 KiB 保护）+ `files_write` 审批与结果双红绿 Diff 卡（LCS，超预算退化） | **基本追平**：审批时即可看到真实改动前后行级 Diff，拒绝原文件被静默覆盖 |
| **Todo 任务计划** | `todo_write` + `foldTodos` + 输入框上方 `todo_bar.dart`（30% 屏高上限） | `todo_write`（兼容 Codex `plan/step`）+ 进度卡自动收起胶囊 | **DALYOKO 小胜**：代码层硬校验最多 1 个 `in_progress`，且同时兼容两套参数格式 |
| **上下文压缩** | 远端异步压缩（requestId 去重恢复，`/compact` 30 分钟超时）；上游先剪枝工具结果（`PRUNE_MARKER`）再摘要 | 本地事务压缩（剪枝 + 5 段摘要 + `<recent-context>` 逐字保留最近用户原文 6000 字预算）+ CAS 检查点分支 + **Token 阈值横幅 + 可选后台预热摘要缓存** | **DALYOKO 更具可追溯性且支持自动化预热**：压缩产物是可见的根检查点分支，原树完整保留；预热缓存默认关闭、开启后仅复用匹配键摘要 |
| **历史回退 / 分叉模型** | 追加式事件日志 + `session/fork`（`forkAt` 切点分叉）；Claude 侧另有 `rewindFiles` 文件回滚 | 原生多叶分支树：气泡 `< n/n >` 切换、分支图、LCS 行级**分支对比**（含 Token 对比）、一键切叶 | **DALYOKO 在“分支可视化与对比”上明显超越**：DSH-GO 更像线性会话按需 fork，DALYOKO 把多分支做成一等公民 |
| **文件级快照回滚（rewindFiles）** | ✅ Claude 后端支持 `rewindFiles` | ✅ 纯 Kotlin 实现：`files_write`/`files_edit` 写前快照（每轮最初 pre-image 唯一保留）+ 任务记录按轮回滚 + `ROLLBACK` 审计步骤 | **已追平核心体验**：无需 Claude SDK；限制是只覆盖文件写/编辑工具，不含 `terminal_run` 等外部副作用（已在 UI 明确告知） |
| **向用户主动提问工具** | ✅ `AskUserQuestion`（自动审批也拦截） | ✅ `ask_user_question`（1–4 题、单选/多选 2–4 选项 + 补充说明卡；PLAN / 任务 ASK / 任务 AUTO_EDIT 均强制弹卡，非任务 ASK 不可见） | **已追平**：同样防自动审批绕过，5 分钟超时自动拒绝并写 `DENY` 审计 |
| **工具执行环境** | 完整 Ubuntu Linux 用户态（bash、ripgrep、node、python、git 等）+ DSH 原生工具集 | 工作区内 Android shell（`terminal_run`，默认关闭）+ 5 个专用文件工具 | **DSH-GO 强得多**：完整 Linux 生态能跑复杂构建/脚本；DALYOKO 的 `terminal_run` 受 Android 自带 toybox/sh 限制 |
| **Slash 命令来源与扩展** | 合并 `host / app / skill / plugin` 四类来源（优先级 `app > host > plugin > skill`），中文别名 + 打分 | 10 个本地内置命令 + `skills/*/SKILL.md` 自动生成的技能 Slash 命令（不遮蔽内置命令，本地展开纯文本提示） | **内置技能扩展已追平可用性**；插件动态命令源仍依赖 DSH-GO 宿主生态 |
| **AGENTS.md 与技能体系** | 依托上游 DSH / Claude Code 原生加载 AGENTS.md 与 Skills | ✅ 任务/PLAN 注入 `AGENTS.md` + `<available-skills>` 目录，`skill_read` 只读工具加载正文，Slash 技能展开 | **已追平本地文件型技能与项目约定加载**（不含远程插件市场） |
| **插件 / MCP / 子代理生态** | ✅ 依托上游 DSH / Claude SDK / Codex 支持插件、MCP、技能、子代理等 | 🟡 原生内置只读子代理 `task`（白名单 `files_list`/`files_read`、并发上限 2、内存循环不落子消息）；无 MCP client 与第三方插件市场 | **子代理基础能力已补齐**（且天然限定只读、无审批绕过风险）；**MCP 与开放插件生态仍是 DSH-GO 最大优势之一** |
| **手机原生能力集成** | 移动端 App 集成（本机 Web 服务、文件等） | 原生 Android Intent 工具（`device_open_url` 打开浏览器/App、`device_share_text` 系统分享）+ 工作区文件管理器直接导出分享 | **DALYOKO 更贴合 Android 原生交互** |
| **数学公式与学术排版** | 常规 Markdown 渲染（Flutter 侧 Markdown/KaTeX 组件） | 离线打包 65 个 KaTeX 资源 + 像素级行内基线对齐 + 表格/高亮/代码高亮 | **DALYOKO 更适合读化学/数学/论文内容** |
| **DeepSeek C 端 ZIP 导入** | 无（面向 DSH/Claude/Codex 会话） | ✅ 支持导入 DeepSeek 官方导出 ZIP 为只读分支档案（防 `..` 路径逃逸） | **DALYOKO 独有**：方便把官方 App 历史搬进来继续聊 |
| **Token 可视化与用量审计** | 支持查看会话用量/对比工具 | 每条消息 Token 明细（含缓存命中与推理 token）+ 分支间 Prompt/Completion Token 对比表 | 两者都有，DALYOKO 把分支 token 差异做成了并排表格 |
| **安全与隐私外部面** | 本机 HTTP/WS 服务 + 可选远端后端（Claude/Codex）；Node 子进程面较大 | 仅 DeepSeek 官方 HTTPS 或用户自行添加的强制 HTTPS 模型端点；各 profile Key 隔离加密不混发；无统计/广告/崩溃上报；无本地监听端口（正式功能） | **DALYOKO 网络与进程攻击面更小** |

---

## 四、结论：DALYOKO 已经超越 / 追平 / 仍落后的地方

### 已经追平或超越 DSH-GO 的点
1. **轻量与秒开**：22.7 MB 纯原生 APK 对比 640MB+ 的 PRoot/Ubuntu/Node 运行时，不依赖本机 Web 服务与 HTTP 回环通信。
2. **运行中插话（Steer）闭环质量**：不仅有 `steer` 入口，而且流式采样可抢占、partial 草稿无损落库、迟到插话不丢、`tool_calls` 取消配对严格完整。
3. **Plan 模式退出审批的防陈旧保护**：`permissionModeRevision` 保证“用户中途改权限后不会误批旧计划”，这一点比多数只校验模式名的实现更稳。
4. **多分支树的产品化体验**：气泡内 `< n/n >`、分支图、并排 Token + LCS 行级分支对比、分支导出，比 DSH-GO 的线性日志 `session/fork` 更直观。
5. **`/compact` 的可追溯与离线原子性**：`<recent-context>` 保留用户原话细节，新检查点落成显式分支，旧分支一键无损切回，纯本地事务完成。
6. **学术阅读与本地档案**：离线 KaTeX 基线级对齐、Token 明细、DeepSeek 官方导出 ZIP 只读导入，这些是 DSH-GO 没有的消费级体验。
7. **多模型 API 灵活接入且 Key 强隔离**：一套原生轻量循环同时支持 DeepSeek、任意 HTTPS OpenAI 兼容端点与 Anthropic Claude Messages API，Key 按 profile 加密隔离，不内嵌数百 MB 运行时。
8. **四项 Agent 原生能力已补齐**：`AskUserQuestion` 提问卡（永不自动放行）、`files_write`/`files_edit` 按轮快照回滚、AGENTS.md + SKILL.md + Slash 技能体系、只读子代理 `task` + Token 阈值横幅与可选预热摘要。

### DSH-GO 仍领先、DALYOKO 尚未具备的点（后续路线候选）
1. **完整 Coding Agent 产品后端与 CLI 生态**：直接驱动上游 DSH、Claude Agent SDK、Codex app-server 的内置工具链与权限体系（DALYOKO 为自研轻量循环接模型 API）。
2. **完整 Linux 工具链与沙箱执行**：Ubuntu 用户态里的 `bash` / `rg` / `git` / `python` / 构建工具（DALYOKO 只有受限的 Android shell 与工作区文件工具）。
3. **开放扩展生态**：MCP 服务器 client、第三方插件市场与插件命令来源（DALYOKO 已有本地文件型 Skills、Slash 技能与只读子代理，但无 MCP 与动态插件）。
4. **更细粒度的权限/沙箱规则**（如按路径白名单写权限、网络开关、可配置放行规则）与远程 DSH 主机连接能力。

> 备注：DALYOKO 的 `phone-engine/` 已经实证了“在 Android App UID 沙盒内通过 `ld.so` 包装运行 glibc Node 24 并启动 DSH Web（监听 `127.0.0.1` + token 鉴权）”在 x86_64 模拟器可行。若未来决定补齐上述 Linux/上游后端能力，可将其做成**按需导入的可选运行时包**（避免基础 APK 膨胀到数百 MB），或先做**局域网/SSH 远程连接桌面 DSH**。当前产品仍坚持纯 Kotlin 原生轻量路线（V4 四项能力均为零新增 Gradle 依赖的纯 Kotlin 实现）。

---

## 五、当前质量基线（截至 2026-12-26，V4）

- **JVM 单元测试**：155 个（22 个测试类），0 失败、0 错误、2 个既有条件跳过。
- **设备仪器测试**（隔离包 `com.example.dalyoko.validation`，Pixel 7 API 36 模拟器）：67 个全部通过（0 失败、0 错误、0 跳过；含 Steer 闭环、取消配对、陈旧审批拒绝、提问卡三档审批与非任务隔离、文件快照回滚、Room v3→v4 迁移、按 profile Key 隔离、只读子代理与预热缓存复用、`files_edit` Diff 卡 Compose UI 测试）。
- **Lint**：`lintDebug` 0 Error（11 Warning、1 Hint）。
- **正式 APK**（不带 `-PisolatedTest=true` 构建）：`D:\Android\DALYOKO\app\build\outputs\apk\debug\app-debug.apk`
  - 包名：`com.example.dalyoko`，大小：22,929,592 字节（约 21.9 MiB）
  - SHA-256：`1b58c11cf5780f3a985dfbef4c9ebe74de8580e367bd483caa0646807daeace2`
  - 已安装至 `emulator-5554` 并完成 5 组全离线 UI 走查（22 张截图）
- 相关报告与截图：
  - `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\REPORT-V4.md`（V4 多服务商 + 4 项原生能力交付报告与 22 张走查截图索引）
  - `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\REPORT-V2.md`（含 DSH-GO / Codex / OpenCode / Qwen Code 源码调研原文路径）
  - `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\REPORT-V3.md`（V3 四项能力测试与走查截图索引）
