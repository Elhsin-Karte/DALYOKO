# DALЁKO（DALYOKO）功能全景与 DSH-GO 对比

更新时间：2026-12-27（V7.0：可信执行/发送快照/可靠撤销（V5.0）+ 人民币预算与费用账本（V5.1）+ 可编辑上下文/持久队列（V6）+ 分支试做（V7））
工程根目录：`D:\Android\DALYOKO`
对比对象：**DSH-GO**（开源第三方客户端 `ccch1mneyyy/dsh-go` / `ccch1mneyyy/dsh-Go`；源码调研基线 **HEAD `9a2c6fe`**，其 `runtime/build-runtime.sh` 内嵌上游 **`@deepseek-ai/dsh@0.3.0-rc.2`**；**连接模式**：调研与对比针对其**手机本机 PRoot/direct 启动 Ubuntu + Node 后，Flutter UI 通过 `127.0.0.1` HTTP/WebSocket 回环连接本机服务**的模式，未实测其他远端主机连接部署形态。非 DeepSeek 官方 C 端 App，也不是上游 `@deepseek-ai/dsh` 本体）。

> 说明：本文中的 DSH-GO 特性均来自上述固定基线的源码事实（详见 `app/build/manual/overnight-2026-12-25/REPORT-V2.md` 第 2.1 节）；DALYOKO 特性均对应当前 `app/src/main` 代码并已通过离线测试与 x86_64 模拟器 UI 走查（真实付费 API 未由代理调用，arm64 真机未由代理测试）。V5、V6、V7 均已获用户授权实现并独立交付（交付报告分别为 `REPORT-V5.0.md`、`REPORT-V5.1.md`、`REPORT-V6.md`、`REPORT-V7.md`）；第 6 节可选 DSH 引擎接入未获授权、未并入主包，单列边界说明。

---

## 一、两者的本质架构差异（理解所有对比的前提）

| 维度 | DALYOKO（делёко） | DSH-GO |
| :--- | :--- | :--- |
| UI 技术栈 | Kotlin + Jetpack Compose（Material 3）原生 | Flutter / Dart（Riverpod + sqlite3） |
| Agent 核心循环 | **自研纯 Kotlin 原生循环**（`AgentEngine` + `TaskCoordinator` + Room 消息树） | **不自写核心循环**：手机本机用 PRoot/direct 跑 Ubuntu rootfs + Node 24，内嵌上游 `@deepseek-ai/dsh` 的 `ReactLoopAgent`，UI 通过 `127.0.0.1` HTTP/WebSocket 调用 |
| 模型/Agent 后端 | **三类模型 API Provider**：内置 DeepSeek 官方、OpenAI 兼容接口（自定义 HTTPS baseUrl，如 OpenAI/ChatGPT 或兼容中转）、Anthropic Claude Messages API（`/v1/messages`）+ **本地离线演示 Provider**（Agent 循环均为自研纯 Kotlin 循环） | 多后端：**DeepSeek Harness（DSH）**、**Claude Code**（动态加载 `@anthropic-ai/claude-agent-sdk`）、**Codex**（app-server JSON-RPC） |
| 运行时构成与冷启动 | 纯原生单 APK 约 **23 MB**（零新增 Gradle 依赖），冷启动即进原生界面，无需下载/解压额外 Linux 运行时 | 基础安装包之外还需部署/解压 Ubuntu rootfs + Node 24 + DSH `node_modules`（解压后 **640 MB+**），冷启动需拉起本机服务（注：APK 压缩安装包体积与 rootfs 解压后目录体积口径不同，不作倍数对比；实质差异是是否依赖额外运行时部署） |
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
- **离线演示模式（免 API Key）**：本地脚本化合成思考链、Markdown、KaTeX 公式、表格、代码块与多步工具链流式输出，全程不联网；内置一键生成 **3 组演示分支档案**（含多分支、Token 统计与工具链），可随时清除。**注意：离线演示是固定/规则化的本地合成演示数据，不是端侧模型推理，也不代表真实模型回答质量或离线推理能力。**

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

### 4. 统一 ExecutionPolicy、三档交互权限与发送快照（V5.0）
- **统一 `ExecutionPolicy`（V5.0-A）**：模式栏、工具下发（`visibleToolNames`）、审批拦截、实际执行与子代理继承共用同一份策略计算，避免界面显示与底层放行不一致。
- **交互三档「聊天 / 计划 / 执行」**（底层映射 `PLAN` / `ASK` / `AUTO_EDIT`，支持 `/permission`）：
  - **聊天**：零工具、零工作区注入（`taskMode=false` 下工具集严格为 `emptySet()`）。
  - **计划（PLAN）**：只读工具 + `ask_user_question` + `exit_plan_mode`；工具下发层与审批层双重硬拦一切写入。
  - **执行**：开放当前工作区工具，子选项为「逐次确认（ASK）」或「自动改工作区文件（AUTO_EDIT）」。AUTO_EDIT **仅自动写入工作区文件**（写 `ApprovalEntity` `AUTO_ALLOW` 审计），Shell（`EXECUTE`）与设备动作（`DEVICE`）始终逐次确认；提问卡也不自动放行。允许自动改文件**不附带自动消费授权**。
  - 旧设置迁移默认最小权限（聊天）；引擎默认 **fail-closed**（未配置审批回调时默认拒绝）。
- **发送快照 prepare → admit → execute（V5.0-B 建立，后按用户要求取消逐条确认弹窗）**：
  - 正常发送、重试、编辑重发、打断发送、Slash 技能与排队项「立即发送」**点发送即直接执行，不再逐条弹「确认发送内容」卡**；内部仍生成 `send_snapshots`（Room 表）并自动 `admit` 准入，执行前再经 `admitForExecution` 二次校验，完成后标 `CONSUMED`。
  - 快照记录服务商 ID 与 label、`endpointHost`、模型 ID、思考模式、权限档位、附件 SHA-256 清单、分支锚点、估算输入 Token、demo 状态及工具授权/凭据版本（不含密钥）。
  - 静默安全兜底：若准入前后发生分支锚点、`baseUrl`、Key 凭据、附件哈希或权限版本不一致，`admit` 自动置 `PAUSED` 并给出原因，不静默错发；队列项绑定 `previousRunId` 仅沿 `COMPLETED` 自然完成节点续发，切分支/换服务商/换 Key/改权限等自动暂停排队项，**绝不自动切换服务商**。预算不足仍弹三选预算框（非逐条确认），工具级审批按权限档位照常执行。
  - 演示模式在统一策略层前置拦截文档上传、摘要外发与网络/终端/设备工具，文件写入使用独立 `filesDir/demo-workspace` 沙盒，不碰真实工作区。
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
- **文件写前快照与冲突安全回滚（对标 `rewindFiles`，V4 起建、V5.0-C 强化）**：`file_snapshots` 与 `file_operations` 双表记录每轮最初 pre-image（≤4 MiB）、`preHash`/`expectedPostHash`/`actualPostHash` 哈希链与 `commitState`；写前快照落库后**回读逐字节比对**，快照失败/超限/回读不一致拒绝覆盖原文件；按规范化相对路径加 `Mutex` 串行。用户确认后若文件被外部改动，登记哈希校验拒绝写入并提示刷新 Diff。回滚前校验当前哈希仍等于本轮最终 `actualPostHash`，不一致（后续轮次或外部修改）**保留当前文件记为冲突**，支持查看冲突 Diff 与「恢复为副本」（绝不覆盖当前文件）；崩溃启动恢复只读核验哈希、绝不自动二次写删文件。仅覆盖 `files_write`/`files_edit`，`terminal_run` 外部副作用不回滚。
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
- **工作区文件页（FilesScreen）**：浏览 `filesDir/workspace` 目录、查看文本内容与完整路径、预览弹窗直接「打开 / 打开方式」、文件行一键打开方式、导入文件到工作区、导出/系统分享文件。
- **产出文件路径与打开超链接**：聊天页写入/编辑文件成功后直接显示产出文件卡片（文件名超链接、相对路径、完整路径、`打开` / `打开方式` / `另存为` / `分享` / `复制路径` 超链接）；「打开方式」弹窗支持 **App 内直接预览文本**、外部系统应用选择器（`FileProvider` `content://` 临时授权，覆盖真实 `workspace` 与演示 `demo-workspace`）；**「另存为」走系统 SAF `ACTION_CREATE_DOCUMENT`**，可直接保存到手机 Download 目录或任意自选文件夹（无需存储权限）；Markdown 回复中的本地工作区文件相对链接同样可点击打开（`http/https` 安全白名单不变，`javascript:`/`file://` 等仍拒绝）。
- **任务记录页（TaskScreen）**：查看每次运行/任务的模型、时间、步骤流水（含上传附件、工具执行、插话等步骤）、带路径与「打开/打开方式」超链接的产出文件卡片、审批请求处理、停止运行与跳转对应对话。
- **DeepSeek C 端导出 ZIP 导入**：导入 DeepSeek 官方导出的聊天记录 ZIP 为本地只读档案；安全路径校验拦截 `..` 逃逸条目（Android 16 实测）；**不导入 `user.json`，不修改原始 ZIP**。
- **Markdown 导出**：按当前分支导出 `.md`（折叠思考过程）。

### 8.5 文档工坊：Markdown / Word（.docx）/ PDF 编辑与导出（纯 Kotlin 零新增依赖）
- **统一「文档工坊」页**：抽屉菜单直达，也可从聊天/任务页产出文件卡片上的 **`编辑`** 超链接直接打开 `.md`/`.txt`/`.docx`；右上角「打开文件」可通过系统文件选择器打开手机上的 PDF / DOCX / MD / TXT。
- **Markdown 编辑**：编辑/实时预览切换、选区格式化工具栏（H1/H2/粗/斜/代码/列表/编号/任务/引用/链接/表格/代码块/分割线）、撤销重做、查找替换（下一个/替换/全部替换）、字数统计，可导出 `.md`、存到工作区或分享。
- **Word（.docx）自研编解码**：读取 `.docx` 转 Markdown（标题、粗斜体/代码、有序无序列表、表格、超链接）；导出标准 `.docx`（Word/WPS 可直接继续编辑、含真实超链接）；以原 `.docx` 为模板写回时保留原样式表、图片二进制与 `sectPr` 页面设置。XML 解析防 XXE、zip 有体积上限保护。
- **PDF 导出与页面管理**：Markdown 一键导出排版精美的矢量中文 PDF（标题/粗斜体/列表/代码/带边框表格/自动分页/页眉页码）；打开 `.pdf` 进入页面管理模式（缩略图预览、删页、前移后移调页序、合并多个 PDF、插入 Markdown 文本页、导出为新 PDF，原文件不修改）。

### 9. 渲染与阅读体验
- **离线 KaTeX 公式渲染**：内置 65 个 KaTeX 本地资源（SHA-256 逐一校验通过），无需联网或 WebView 远程加载；行内公式做像素级基线对齐（实测误差 < 3px），支持公式缩放。
- **Markdown 增强**：表格、代码块语法高亮、行内代码、引用、高亮、任务列表（`- [ ]`）、链接、分隔线。
- **Token 用量可视化**：展示 Prompt / Completion / Total / 缓存命中 / 推理 token 明细。
- **滚动与键盘细节**：绝对底部跟随（`scrollToAbsoluteBottom`），用户上翻后不抢滚动、提供回到底部瞬跳；`adjustResize` + `imePadding` 修复了键盘双重顶起与顶栏出屏问题。

### 10. 隐私与安全底线
- 不接统计、广告或第三方崩溃上报；模型网络请求仅发往 DeepSeek 官方 HTTPS 或用户本人自行添加并验证为 HTTPS 的服务商 `baseUrl`（不开放 `http://` 明文流量）。
- 不读取/打印/记录 API key 或聊天正文；未获用户输入前 App 内无 Key 可用；各服务商 Key 独立加密槽位隔离，绝不跨服务商发送。
- 无新增外部 Gradle 依赖；与 DALEKO 主工程完全隔离。

### 11. 人民币预算与费用账本（V5.1，Room v6）
- **统一预算门禁 `BudgetGate` + `UsageLedger`**：接在 `ModelProvider` 下方的真实 HTTP 层（DeepSeek/OpenAI 兼容与 Anthropic 客户端内），内部 HTTP 兼容重试、打断重采样、子代理、手动摘要、设置页测试请求等每一次真实尝试都独立分配 `attemptId` 与父请求 ID 并计数，按唯一 ID 幂等预留与结算，不按助手气泡计费。
- **原子预留与共享预算池**：金额以整数微元记录；父子任务、摘要、预热与重试共享预算池，按剩余额度收紧输出上限并受单任务最大请求次数与每日预算约束；并发争用同一余额时预算只够一次则最多一个请求出网。按服务商、端点、模型、币种、生效日期匹配价目表并保存价格快照（支持自定义单价）；区分缓存命中/未命中/写缓存/输出，外币保留原币并注明汇率来源与日期的人民币折算。
- **异常不记免费**：取消、断流或缺失 `usage` 记「待核对」（支持手动核对并幂等回补预留），无可靠价格标「未定价」单列；严格预算模式下无可靠价格或上界时暂停发送。
- **完整 UI 与账本留存**：输入框上方可展开费用预估栏（预估区间、正文/工具/附件/输出预留/缓存说明）；任务记录展示「已结算/已预留/待核对/剩余预算」与逐条账本；设置页支持预算参数、输出上限档位、汇率、自定义单价、按日期/服务商/模型/工作区汇总与**不含会话正文的 CSV 导出**。预算不足提供「停止并保留成果／缩减范围／本次追加预算」三选，不自动跨服务商续跑。
- **数据边界**：子代理与自动预热默认关闭；旧消息不补造消费；删会话保留无正文费用汇总避免重置日限额。客户端预算只是本地请求限制，最终扣费以供应商账单为准；账本只统计经过本应用的调用。

### 12. 可编辑上下文与应用级持久队列（V6，Room v7）
- **可编辑上下文面板**：固定约束（`P1..Pn` 编号与原文溯源）、当前分支消息勾选与其他分支显式引用、最近轮数保留、附件勾选、工具组白名单（与权限档位交集）与发送前 Token 减少比例预览；分段摘要缓存复用未变化前缀，摘要条目绑定 `sourceMessageIds` 可「跳原文」非破坏切回来源分支定位。
- **持久队列与草稿恢复**：五种状态（待确认/等待预算/结果待核对/已中断/已完成）落 Room；进程重启只做核对绝不盲目重跑扣费，手动停止落 `已中断` 不再扣费；草稿防抖落盘并在 `onCleared` flush，杀进程后自动恢复。详细实现与边界见第六节。

### 13. 分支试做 A/B 对比与局部采用（V7，Room v8）
- 从任意完整节点创建 A、B 试做分支，继承共同前缀（不复制重复消息行）并共享同一预算池（HTTP 层 `BudgetGate` 原子拦截）；临时沙盒隔离运行、只存相对基准的行级变更段；工具白名单硬限定 `files_list/files_read/files_write/files_edit`。
- 对比页展示回答 Diff、文件 Diff、引用来源、验证结果与增量成本；支持整文件/按段采用、采用前基准哈希重验与冲突预览、撤销采用逐字节哈希校验恢复；结果卡输出 MD/TXT/CSV/PDF，三关实时复核通过才显示「已生成」，支持直接打开、预览、另存、分享、回到来源。详细实现与边界见第六节及 `REPORT-V7.md`。

---

## 三、DALYOKO vs DSH-GO 逐项对比表

图例：✅ 完整具备 ｜ 🟡 部分具备 / 语义略有差异 ｜ ❌ 不具备

| 对比项 | DSH-GO | DALYOKO | 评价与差异说明 |
| :--- | :--- | :--- | :--- |
| **运行时构成与存储开销** | Flutter UI + 需额外部署 Ubuntu rootfs + Node 24 + DSH 依赖树（解压后目录 **640MB+**，与压缩 APK 口径不同） | 纯 Kotlin 原生单 APK **23.96 MB（22.85 MiB）**（压缩安装包口径），开箱即用，无需额外下载 Linux/Node 运行时 | **DALYOKO 部署更轻**：无运行时下载解压与冷启动拉起本机服务开销（不以 APK 大小与解压目录大小直接比倍数） |
| **Agent 后端数量** | 3 后端：DSH、Claude Agent SDK、Codex app-server（基于调研 HEAD `9a2c6fe`） | 自研 Kotlin 循环接三类模型 API：DeepSeek、OpenAI 兼容（自定义 HTTPS baseUrl）、Anthropic Claude `/v1/messages` + 本地离线演示 | **路线不同、各有侧重**：DSH-GO 复用完整 Coding Agent 产品后端；DALYOKO 模型 API 接入更灵活（可自定义任意 OpenAI 兼容中转/Claude 端点），但 Agent 循环为自研轻量循环 |
| **免 Key 本地体验（非端侧推理）** | 需本机 Node/DSH 起来，模型仍需 Key 或已配置后端 | 内置本地脚本化离线演示 Provider + 3 组演示档案，免 Key 免网络体验 UI 与工具流程 | **DALYOKO 便于试用界面流程**：装完即可体验分支、公式、工具审批；**但离线演示不是端侧模型推理，不能替代真实模型能力** |
| **运行中输入模式** | `SendMode { now, steer, queue, interrupt }` | 四模式齐备：发送 / ↳ Steer / ⚡ 打断发送 / ↑ 排队 | **已追平**。DSH-GO 的 steer 主要依赖上游 DSH `PromptMode.steer`；DALYOKO 在自研循环里实现了**流式采样抢占 + partial 草稿落库保留** |
| **插话时 partial 处理与配对** | 上游事件日志追加；Codex `turn/steer` 被拒时降级为排队 | 采样取消保留 turn Job，partial 存为独立 COMPLETED 节点再挂插话 USER；取消时未答 `toolCallId` 自动补齐 CANCELLED 结果 | **DALYOKO 对链完整性的保护非常明确**，且引擎层强制不可见工具拒绝也配对 |
| **权限档位丰富度与统一策略** | DSH：`read-only / workspace-write / danger-full-access / auto / custom`；Claude：`default / acceptEdits / plan / bypassPermissions`；Codex：`read-only / auto / full-access` × sandbox | 交互三档「聊天 / 计划 / 执行」（执行下分「逐次确认 / 自动改工作区文件」子选项），统一 `ExecutionPolicy` 贯通工具下发与审批；Shell/设备动作始终逐次确认 | **DSH-GO 档位更细**（有完全放行/沙箱网络开关/可写根配置）；DALYOKO 刻意不提供 bypass/yolo 全放行档，且策略单源一致性更强 |
| **Plan 模式硬门禁与退出审批** | Claude/Qwen 风格 `plan` 档；自动审批永不放行 `ExitPlanMode`/`AskUserQuestion` | 工具注册表 + 审批双层硬拦非只读；`exit_plan_mode` 专用审批卡 + **`permissionModeRevision` 防陈旧批准** | **DALYOKO 在防陈旧审批上更严谨**：用户中途改模式会使旧审批自动失效并落审计 |
| **局部编辑与 Diff 预览** | 上游 Edit 工具 + `diff_view.dart`（LCS，超 400×400 行退化整段） | `files_edit`（唯一匹配/64 KiB 保护）+ `files_write` 审批与结果双红绿 Diff 卡（LCS，超预算退化） | **基本追平**：审批时即可看到真实改动前后行级 Diff，拒绝原文件被静默覆盖 |
| **Todo 任务计划** | `todo_write` + `foldTodos` + 输入框上方 `todo_bar.dart`（30% 屏高上限） | `todo_write`（兼容 Codex `plan/step`）+ 进度卡自动收起胶囊 | **DALYOKO 小胜**：代码层硬校验最多 1 个 `in_progress`，且同时兼容两套参数格式 |
| **上下文压缩** | 远端异步压缩（requestId 去重恢复，`/compact` 30 分钟超时）；上游先剪枝工具结果（`PRUNE_MARKER`）再摘要 | 本地事务压缩（剪枝 + 5 段摘要 + `<recent-context>` 逐字保留最近用户原文 6000 字预算）+ CAS 检查点分支 + **Token 阈值横幅 + 可选后台预热摘要缓存** | **DALYOKO 更具可追溯性且支持自动化预热**：压缩产物是可见的根检查点分支，原树完整保留；预热缓存默认关闭、开启后仅复用匹配键摘要 |
| **历史回退 / 分叉模型** | 追加式事件日志 + `session/fork`（`forkAt` 切点分叉）；Claude 侧另有 `rewindFiles` 文件回滚 | 原生多叶分支树：气泡 `< n/n >` 切换、分支图、LCS 行级**分支对比**（含 Token 对比）、一键切叶 | **DALYOKO 在“分支可视化与对比”上明显超越**：DSH-GO 更像线性会话按需 fork，DALYOKO 把多分支做成一等公民 |
| **文件级快照回滚（rewindFiles）** | ✅ Claude 后端支持 `rewindFiles` | ✅ 纯 Kotlin 实现：`files_write`/`files_edit` 写前快照（每轮最初 pre-image 唯一保留）+ 任务记录按轮回滚 + `ROLLBACK` 审计步骤 | **已追平核心体验**：无需 Claude SDK；限制是只覆盖文件写/编辑工具，不含 `terminal_run` 等外部副作用（已在 UI 明确告知） |
| **可编辑上下文与选段溯源** | `/compact` 由上游/远端压缩流程处理，未见用户逐段勾选与逐条原文溯源面板（就本次核对基线） | 可编辑上下文面板：固定约束 `P1..Pn`、摘要 `Sk` 关联原文节点 ID 可跳原文、跨分支显式引用、按需附件与工具组白名单、减少比例预览与分段摘要缓存 | **DALYOKO 可控性与可追溯性更强**（摘要生成仍需模型可用或离线演示合成） |
| **应用级持久队列与防重复扣费恢复** | 会话恢复依赖上游后端与宿主服务状态 | Room 持久队列五状态恢复：重启只核对不盲目重跑，未知运行结果落「结果待核对」，手动停止落「已中断」不再扣费；草稿杀进程不丢 | **DALYOKO 对「不自动重跑扣费」语义更明确保守** |
| **双版本分支试做与局部采用** | `session/fork` 分叉对话；文件改动直接在工作区或依赖宿主回滚，无独立试做沙盒增量层（就本次核对基线） | A/B 试做共享总预算池（HTTP 层原子拦截）、临时沙盒只存行级增量段、4 文件工具白名单、整文件/按段采用、基准重验冲突预览、撤销逐字节恢复、MD/TXT/CSV/PDF 结果卡三关实时校验 | **DALYOKO 把「试做—对比—局部采用—撤销」做成独立产品闭环**（限受控文件工具，不含 Shell） |
| **向用户主动提问工具** | ✅ `AskUserQuestion`（自动审批也拦截） | ✅ `ask_user_question`（1–4 题、单选/多选 2–4 选项 + 补充说明卡；PLAN / 任务 ASK / 任务 AUTO_EDIT 均强制弹卡，非任务 ASK 不可见） | **已追平**：同样防自动审批绕过，5 分钟超时自动拒绝并写 `DENY` 审计 |
| **工具执行环境** | 完整 Ubuntu Linux 用户态（bash、ripgrep、node、python、git 等）+ DSH 原生工具集 | 工作区内 Android shell（`terminal_run`，默认关闭）+ 5 个专用文件工具 | **DSH-GO 强得多**：完整 Linux 生态能跑复杂构建/脚本；DALYOKO 的 `terminal_run` 受 Android 自带 toybox/sh 限制 |
| **Slash 命令来源与扩展** | 合并 `host / app / skill / plugin` 四类来源（优先级 `app > host > plugin > skill`），中文别名 + 打分 | 10 个本地内置命令 + `skills/*/SKILL.md` 自动生成的技能 Slash 命令（不遮蔽内置命令，本地展开纯文本提示） | **内置技能扩展已追平可用性**；插件动态命令源仍依赖 DSH-GO 宿主生态 |
| **AGENTS.md 与技能体系** | 依托上游 DSH / Claude Code 原生加载 AGENTS.md 与 Skills | ✅ 任务/PLAN 注入 `AGENTS.md` + `<available-skills>` 目录，`skill_read` 只读工具加载正文，Slash 技能展开 | **已追平本地文件型技能与项目约定加载**（不含远程插件市场） |
| **插件 / MCP / 子代理生态** | ✅ 依托上游 DSH / Claude SDK / Codex 支持插件、MCP、技能、子代理等 | 🟡 原生内置只读子代理 `task`（白名单 `files_list`/`files_read`、并发上限 2、内存循环不落子消息）；无 MCP client 与第三方插件市场 | **子代理基础能力已补齐**（且天然限定只读、无审批绕过风险）；**MCP 与开放插件生态仍是 DSH-GO 最大优势之一** |
| **手机原生能力集成与跨应用辅助** | 移动端 App 集成（本机 Web 服务、文件等） | 原生 Android Intent 工具体系（`device_open_url`、`device_share_text`，新增 `device_open_app` 按名称/包名拉起本机 App、`device_set_reminder` 系统闹钟/日历、`device_save_note` 本地备份+剪贴板+备忘录分享、`device_compose_message` 文案带入微信选联系人页、`device_dial` 只填号不代拨、`device_compose_sms` 短信代写预填不代发）+ 免模型直达「跨应用与提醒」页 + 设备动作逐次确认 | **DALYOKO 更贴合 Android 原生交互且不碰灰产代点**：全部走公开 Intent/Sharesheet，最后拨打/发送由人确认，规避行业模拟点击风控 |
| **数学公式与学术排版** | 常规 Markdown 渲染（Flutter 侧 Markdown/KaTeX 组件） | 离线打包 65 个 KaTeX 资源 + 像素级行内基线对齐 + 表格/高亮/代码高亮 | **DALYOKO 更适合读化学/数学/论文内容** |
| **发送快照与免确认直发** | 各后端原生 prompt 入队/steer 语义（发消息即发送） | 默认发消息即直接执行（不逐条弹确认卡）；内部发送快照 + 自动 `admit`/`admitForExecution` 一致性校验，漂移项自动 `PAUSED`；队列项绑定 `previousRunId` 防跨分支误续发 | **两者日常发送体验一致（即发即走）**，DALYOKO 在底层多一层快照一致性防漂移保护且不增加点击负担 |
| **人民币预算与逐尝试账本** | 各后端自带用量展示/计费事件 | `BudgetGate` HTTP 层逐次尝试原子预留与幂等结算、共享预算池、价格快照与自定义单价、待核对/未定价/严格模式、无正文 CSV 导出、预算耗尽三选 | **DALYOKO 成本护栏更细**：覆盖重试/子代理/摘要等每次真实请求；但客户端预算不等于供应商账单 |
| **DeepSeek C 端 ZIP 导入** | 源码核对基线未见面向 DeepSeek 官方导出 ZIP 的入口（面向 DSH/Claude/Codex 会话） | ✅ 支持导入 DeepSeek 官方导出 ZIP 为只读分支档案（防 `..` 路径逃逸，不导入 `user.json`） | **DALYOKO 提供该导入入口**（仅对比本次核对的 DSH-GO 基线，**不宣称行业独有**） |
| **Token 可视化与用量审计** | 支持查看会话用量/对比工具 | 每条消息 Token 明细（含缓存命中与推理 token）+ 分支间 Prompt/Completion Token 对比表 | 两者都有，DALYOKO 把分支 token 差异做成了并排表格 |
| **安全与隐私外部面** | 本机 HTTP/WS 服务 + 可选远端后端（Claude/Codex）；Node 子进程面较大 | 仅 DeepSeek 官方 HTTPS 或用户自行添加的强制 HTTPS 模型端点；各 profile Key 隔离加密不混发；无统计/广告/崩溃上报；无本地监听端口（正式功能） | **DALYOKO 网络与进程攻击面更小** |

---

## 四、结论：DALYOKO 已经超越 / 追平 / 仍落后的地方

### 已经追平或超越 DSH-GO 的点
1. **免部署重运行时与秒开**：单 APK 23.96 MB（22.85 MiB，压缩安装包口径），无需下载/解压 Ubuntu/Node 运行时（解压后 640MB+，两种体积口径不直接比较），冷启动不拉起本机 Web 服务与回环通信。
2. **运行中插话（Steer）闭环质量**：不仅有 `steer` 入口，而且流式采样可抢占、partial 草稿无损落库、迟到插话不丢、`tool_calls` 取消配对严格完整。
3. **防陈旧与发送前快照保护（不牺牲直发流畅度）**：`permissionModeRevision` 防误批旧计划；发送快照固定服务商/端点/模型/附件哈希/分支锚点并自动准入校验，变化即自动 `PAUSED`，用户日常发消息无需多点一次确认。
4. **多分支树的产品化体验**：气泡内 `< n/n >`、分支图、并排 Token + LCS 行级分支对比、分支导出，比 DSH-GO 的线性日志 `session/fork` 更直观。
5. **`/compact` 的可追溯与本地原子性**：`<recent-context>` 保留用户原话细节，新检查点落成显式分支，旧分支一键无损切回，纯本地事务完成（模型摘要调用本身需模型可用或离线演示合成）。
6. **学术阅读与本地档案体验**：离线 KaTeX 基线级对齐、Token 明细、DeepSeek 官方导出 ZIP 只读导入（ZIP 导入不宣称行业独有）。
7. **多模型 API 灵活接入且 Key 强隔离**：一套原生轻量循环同时支持 DeepSeek、任意 HTTPS OpenAI 兼容端点与 Anthropic Claude Messages API，Key 按 profile 加密隔离，不内嵌数百 MB 运行时。
8. **四项 Agent 原生能力已补齐**：`AskUserQuestion` 提问卡（永不自动放行）、`files_write`/`files_edit` 按轮快照回滚、AGENTS.md + SKILL.md + Slash 技能体系、只读子代理 `task` + Token 阈值横幅与可选预热摘要。

### DSH-GO 仍领先、DALYOKO 尚未具备的点（后续路线候选）
1. **完整 Coding Agent 产品后端与 CLI 生态**：直接驱动上游 DSH、Claude Agent SDK、Codex app-server 的内置工具链与权限体系（DALYOKO 为自研轻量循环接模型 API）。
2. **完整 Linux 工具链与沙箱执行**：Ubuntu 用户态里的 `bash` / `rg` / `git` / `python` / 构建工具（DALYOKO 只有受限的 Android shell 与工作区文件工具）。
3. **开放扩展生态**：MCP 服务器 client、第三方插件市场与插件命令来源（DALYOKO 已有本地文件型 Skills、Slash 技能与只读子代理，但无 MCP 与动态插件）。
4. **更细粒度的权限/沙箱规则**（如按路径白名单写权限、网络开关、可配置放行规则）与远程 DSH 主机连接能力。

> 备注：DALYOKO 的 `phone-engine/` 已经实证了“在 Android App UID 沙盒内通过 `ld.so` 包装运行 glibc Node 24 并启动 DSH Web（监听 `127.0.0.1` + token 鉴权）”在 x86_64 模拟器可行。若未来决定补齐上述 Linux/上游后端能力，可将其做成**按需导入的可选运行时包**（避免基础 APK 膨胀到数百 MB），或先做**局域网/SSH 远程连接桌面 DSH**。当前产品仍坚持纯 Kotlin 原生轻量路线（V4 四项能力均为零新增 Gradle 依赖的纯 Kotlin 实现）。

---

## 五、当前质量基线（截至 2026-12-28，V5–V8 全部实现 + V7.2–V8.3 数据完整性、执行一致性、文件恢复与上下文可靠性加固版：Room v11）

- **Room 数据库版本**：**v11**（`MIGRATION_10_11` 对 `file_snapshots` 非破坏 `ALTER TABLE` 新增可空 `originalSha256`/`originalSizeBytes` 并按 keyset 分页交叉首操作 `preHash` 回填；V8.2 及之前保持 v10，V8.3 因 Bug 37 原始哈希持久化升 v11）。源码与隔离测试包为 v11；模拟器上正式包仍为旧 V7.2.1 安装包未覆盖，正式库实测仍 `user_version=10`、26 会话、141 消息、39 条运行记录零变化；**一旦设备升级 v11 库后，不能再直接降级覆盖装回 Room v10/v9（V7.x）旧包**。
- **JVM 单元测试**：**248 项（45 个测试类），0 失败、0 错误、2 项既有条件跳过**。含差异算法穷举 **4,761 对**与固定种子随机 **5,000 对**往返精确相等、**2,000 对**冲突未确认不改目标字节等性质测试，以及预算对账防提前结算、JSON 5 万层深度 `StackOverflowError` 防护与模糊测试、CSV 公式注入中和、HTTP/SSE 响应体上限与 2 万行解析基准、分配 A/B 基准、Markdown AST 缓存，以及 **V8.3 上下文完整性纯 JVM 测试**（最近完整轮、策略版本缓存键、长消息滑窗全覆盖与关键词一致性、110 万字无中段省略与分层摘要取消、负减少率文案、16 段显式上限、本地摘要统计分离）。
- **设备仪器测试**（隔离包 `com.example.dalyoko.validation`，与正式构建分开执行，Pixel 7 API 36 / Android 16 **x86_64 模拟器** `emulator-5554`，限制 2 GB RAM / 2 核）：干净全量 **247 项全部通过（0 失败、0 错误、0 跳过）**，迁移测试 **`DatabaseMigrationTest` 10/10 + `MigrationMatrixInstrumentedTest` 5/5（合计 15/15）** 通过（覆盖 v1–v10 各起点非破坏升 v11、回填快照原始哈希、重复启动幂等）。**V8.3** 一次性落地外部评审第四轮 Bug 34–53 中全部剩余 19 项新修复（Bug 42 在 V8.2 已修并加防回归守卫），27 个新测试修复前先 RED 后 GREEN；回滚实现快照+操作记录同一事务、严格工作区解析（禁回退默认目录、不重建已删目录，支持用户指定目录导出副本）、单文件锁内立即落库与幂等重试、快照原始哈希交叉校验、完整文件哈希预览、新建文件禁恢复空副本并新增当前版本副本；上下文保留最近完整轮（含助手回答）、长消息滑窗分段、无中段省略分层摘要、预览与生成共享显式引用、负减少率显示增加、16 段硬上限三层拦截、演示本地摘要 0 模型调用计数；自检扩至 **8 维度**（跨会话父节点、O(n) 迭代环路检测、快照哈希深度/快速模式、一致性读事务+事务外磁盘检查）。并落地评审优先推荐的 **`.dalyoko` 完整备份与验证恢复**（设置页 SAF 入口、零新增权限、默认不含任何 API Key、SHA-256 全条目校验后恢复、原子替换保护旧备份、合并保留原 ID 与独立副本新 ID 两种模式、子集导出）与数据库升级测试矩阵。详见 `REPORT-V8.3-ROLLBACK-CONTEXT-BACKUP.md`（上一轮报告 `REPORT-V8.2-EXECUTION-AND-MEMORY.md`）。
- **Lint**：`lintDebug` **0 Error**（40 Warning、1 Hint，与既有精确基线一致；未改 Manifest、零新增权限、零新增 Gradle 依赖）。
- **正式 APK 说明（按用户约定）**：日常代码更新默认不打包不装机，用户明确要打包/装机时才构建安装。按用户 2026-12-28 要求已构建归档 V8.3 正式包（仅归档、未安装；本机最近归档）：
  - `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v8.3-room11.apk`（Room v11，包名 `com.example.dalyoko`，大小 24,372,571 字节，SHA-256 `71cd9e5aafeec3a25f2a4ec814d0982a0ec32fef61f6fcee09b7fe21d95849df`，签名证书与既有正式留档一致；装到设备后库升 v11，**不可**再降级覆盖装回 v10 旧包）
  - 上一轮留档（Room v10，不含 V8.1–V8.3 代码）：`DALYOKO-v7.2.1-room10.apk`（大小 24,192,347 字节，SHA-256 `5d36ebf1e75ee0c092744a77ea21820ef1006eb5c5be06bbd38dec1afe3b2161`）
  - 更早留档（同为 Room v10）：`DALYOKO-v7.2-room10.apk`、`DALYOKO-v8.0-room10.apk`；Room v9/v8 留档（已升 v10/v11 的设备**不能**直接覆盖装回）：`DALYOKO-v7.1-r3-room9.apk` 等。
- **V8 与可选引擎边界**：老大 `KIMI-DALYOKO-V7.1-V8.md` 第三节 **V8 已实施并交付**（成果验收「部分完成 · 1/2」与独立持久化、内容条件与可点证据、外部应用待用户确认、用户触发只补缺失项与两次同参失败熔断、三个原生只读检索工具）；按老大要求**暂缓 Linux、跨应用控屏、插件市场与多代理扩张**；`phone-engine/` 与真实 DSH 可选接入 `SessionBackend` 及付费对照评测仍需 arm64 真机条件与用户单独明确授权。
- **结果边界**：代理测试全程离线，**未调用真实付费 API**（真实 API 未由代理测试）；MockWebServer 仅用于 JVM 单测；设备验证均在 **x86_64 模拟器**完成，**arm64 真机走查未测**（详见 `REPORT-V7.1-FIX.md` 第六节）；离线演示为本地脚本化合成数据，**不等于端侧推理或真实模型表现**。
- 相关报告与截图：
  - `D:\Android\DALYOKO\REPORT-V7.1-FIX.md`（老大 V7.1 任务书修复报告，仓库内已提交；本机副本与证据在 `app/build/manual/overnight-2026-12-25/v7_1_fix/` 与 `REPORT-V7.1-FIX.md`）
  - `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\REPORT-V7.1.md`（此前跨应用设备能力、提问卡防卡死修复交付报告）
  - `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\MOBILE-AGENT-RESEARCH-2026-12.md`（2026 年底手机 Agent 用户需求、生态墙与监管调研及路线图建议）
  - `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DSH-CONNECTION-PROBE-2026-12-27.md`（手机连电脑 DSH 实测报告与安全接入方案）
  - `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\REPORT-V7.md`（V7 分支试做交付报告与 `v7/` 截图）
  - `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\REPORT-V6.md`（V6 可编辑上下文与持久队列交付报告与 `v6/` 截图）
  - `D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\REPORT-V5.1.md`（V5.1 预算账本、Schema 热修、取消逐条确认直发、文件超链接、文档工坊交付证据）

---

## 六、V6 / V7 交付实现与可选引擎对照评测边界

> 用户已于 2026-12-26 明确选择「V6 和 V7 都解锁实现」，V6（Room v7）与 V7（Room v8）均已按 `KIMI-DALYOKO-V5-V7.md` 第 4–5 节实现并独立出包交付。第 6 节「真实 DSH 作为独立可选组件接入 `SessionBackend`」仍属未授权边界（仅保留原则），未并入主包。

### 已实现的 V6 / V7 核心能力一览

- **V6 可编辑上下文 `/compact`（Room v7）**：
  - 固定事实、消息引用（默认当前分支，其他分支仅显式勾选才混入）、最近几轮逐字保留、按需附件、工具组白名单（与权限档位交集）与发送预览 Token 减少比例；
  - **本机分段索引**（关键词索引 + 显式/关注点选段）替代旧版超长转录首尾截断；分段 key 绑定 `nodeId + 内容版本哈希`，共享前缀未变化部分直接命中 `segment_summaries` 缓存复用，不为未变化部分重复请求摘要模型，原消息记录全保留；
  - **摘要逐条关联原文**：每条摘要记录 `sourceMessageIds`（原文消息节点 ID 列表）并持久化在 `context_checkpoints`，固定事实标注 `P1..Pn` 与溯源节点 ID，面板提供「跳原文」非破坏切回来源分支定位原文。
- **V6 应用级持久化队列与草稿（Room `scheduled_tasks` / `persistent_drafts` + `JobScheduler`）**：
  - 持久队列五种恢复状态：`待确认`、`等待预算`、`结果待核对`、`已中断`、`已完成`（另含运行中瞬态 `RUNNING`）；
  - 进程重启恢复时：结果未知或上次未确认完成的 `RUNNING` 项一律转 `结果待核对`（若 DB 证实对应 run 已 `COMPLETED` 则直接关联结果标 `已完成`），**绝不自动重跑扣费**；用户手动停止立即落 `已中断` 并取消任务，不自动继续扣费；等待预算项不自动跨服务商续跑；
  - 离开聊天页不丢草稿（防抖落 Room + `onCleared` 用进程级 `appScope` NonCancellable flush，杀进程重启后自动恢复）；
  - `JobScheduler` 唤醒只做状态核对（`NETWORK_TYPE_NONE`、`BIND_JOB_SERVICE` 权限保护），不在后台盲目执行扣费任务；日常普通发送保持用户要求的**免确认直发**（只有显式加入持久队列/重启待确认项才显示待确认）。
- **V7 分支试做（Room v8，`trial_*` 5 张表）**：
  - 从任意完整基准节点创建 A、B 两个试做分支：各自独立试做会话继承共同前缀资料（公共前缀只读引用不复制重复消息行）并**共享同一总预算池** `poolKey = trial:<groupId>`（`BudgetGate` 在 HTTP 层原子预留拦截）；
  - **只存相对基准的增量**：运行期各分支在独立临时沙盒目录运行，跑完计算与基准文件的 LCS 变更段 `ChangeSegment`（只存变化段而非整文件副本），写入 `trial_file_changes` 后立即删除临时沙盒目录；未修改文件直接引用基准；
  - **严格工具白名单**：`toolWhitelist` 硬限定 `files_list/files_read/files_write/files_edit` 四个受控文件工具，模型下发、Registry、审批、可见集四层拦截，关闭 Shell、网络与外部副作用设备动作；
  - **对比页**：展示回答 LCS 差异、文件差异、引用来源（基准节点、共同前缀条数、A/B 来源会话可跳转、变更文件）、验证结果（各文件格式检查与状态）、各分支增量成本（按各自 `runId` 账本汇总）与共享池总占用；
  - **采用与撤销**：支持整文件采用、按差异段勾选按段采用（如只把 B 的一段合入 A 而不带 B 的其他段）、冲突预览（基准重验哈希不一致或段原文在目标中失配时拒绝静默覆盖、展示红绿 Diff 预览，用户显式确认才合入）、撤销采用（采用前记录 `preHash`/`preHunksJson` 或工作区 `preBytes`，撤销恢复并校验哈希逐字节一致）；
  - **结果卡交付**：Markdown（`.md`）、文本（`.txt`）、CSV（`.csv`，提取 Markdown 表格或单列文本）、PDF（自研矢量排版 `.pdf`）；直接打开、预览、另存（SAF）、分享、回到来源（跳转来源试做对话）；只有文件存在、可读、格式检查全通过（实时复核 UTF-8/CSV 列数/Markdown 围栏/PDF 头与 `PdfRenderer` 页数）才显示 **`已生成`**，被篡改/删除后实时显示 `未生成`。

### 原规划验收指标与实测对照（保留存档）
- **可编辑上下文 `/compact`**：
  - 支持用户勾选/编辑**固定事实、消息引用、最近几轮、按需附件、工具组与发送预览**后再发送；
  - 默认只作用于**当前分支**，其他分支内容只接受**显式引用**（绝不自动混入）；
  - 摘要**逐条关联原文**，点击可跳转回来源消息；
  - 替换 `ContextCompactor` 当前的「超长转录只保留首尾」：改为**先在本机做分段索引，再按选中段生成摘要**；
  - **共享前缀缓存**：按消息节点与内容版本复用未变化的公共前缀，保留原始记录，不为未变化部分重复请求模型。
- **应用级持久化发送调度（替代内存队列 `SendQueue.kt`）**：
  - 队列与草稿持久化到应用级存储与调度器，**离开聊天页不丢草稿**；
  - 进程重启恢复后明确展示五种状态：**待确认、等待预算、结果待核对、已中断、已完成**；
  - **停止任务后不自动继续扣费**；进程恢复后对结果未知的操作不自动重复执行；
  - 按 Android 允许的后台运行类别（前台服务/WorkManager 约束任务等）逐项验证，不能保证后台持续运行的任务必须可恢复到一致状态。
- **V6 验收指标**：
  - 合成档案规模：**1,195 节点、372 叶分支、6 个附件引用、2 个文件**；
  - 从节点 1230 切到 1218 的分支切换中，**另一分支独有内容零混入**；
  - 中间埋入的 **10 条约束逐条可追溯**到原文；
  - 相同问题、相同模型下，目标输入量较 **V4 完整分支减少至少 60%**，且把摘要生成与预热费用另计后，**整组任务总成本仍下降**；
  - **杀进程后队列可找回**，且不自动重复执行结果未知的操作。

#### V7 原规划要求与验收指标（已实测）
- **双试做分支与共享预算**：从任意完整节点创建 A、B 两个试做分支，继承共同资料并**共享同一总预算**；每条分支只保存相对基准的变化（增量存储）。试做模式**只允许受控文件工具**，关闭任意 Shell 与会产生外部副作用的设备动作。
- **试做对比页**：展示**回答差异、文件差异、引用来源、验证结果和各分支增量成本**；支持**整文件采用、按段采用、冲突预览、撤销采用**；采用前必须**重验基准版本**，基准已改变则禁止静默覆盖。
- **结果卡交付**：交付 Markdown、文本、CSV、PDF 结果文件，支持直接打开、预览、另存、系统分享、回到来源消息；只有**文件存在、可读且格式检查通过**后才显示「已生成」。
- **V7 验收指标**：两条分支并行修改同名文件互不影响；选取 B 的一段合入 A 后执行撤销，能**逐字节恢复**原状；任一分支超预算停止时，**另一分支已完成的结果不丢失**。

### 可选引擎与对照评测原则（第 6 节未授权接入边界保留，`phone-engine` 边界不变）
- **`phone-engine` 与主产品能力分开**：
  - 保留 `phone-engine` 试验目录，模拟器上的 PoC 启动记录**不算作主应用已交付能力**；
  - 真实 DSH 若未来作为**独立可选组件**引入，必须在 **SDK 37（Android 16+ 目标环境）arm64 物理真机**上实测证明：引擎启动、授权工作区、工具调用、停止、重启恢复、数据隔离六项全部通过后，才允许接入 `SessionBackend`；
  - 不降低目标 SDK（保持 targetSdk 37），不在基础安装包强制捆绑 Linux，不修改桌面环境。
- **与 DSH Go 的同条件对照评测纪律**：
  - **同机、同服务商、同模型、同输入、相同权限与缓存条件**，固定 **DSH Go 发布版本**（注明具体版本号与连接模式，不只写浮动 HEAD）；
  - 先做**零费用合成回归**；任何**真实付费对测必须另行获得用户授权并设定预算上限**；
  - 三个固定场景：① **长档案定位续聊**；② **限定费用整理资料**；③ **双版本试改再撤销**。每个场景**至少运行 5 次**，比较：成功次数、中位用时、点击次数、输入量、费用、误操作次数；
  - 对方不支持或未能实测的场景**单独列出，不强行打分**；
  - 只有在**至少两项成功率不低于对方、且中位用时或费用下降 30%**，并且**无越权、无误发、无数据损失**的前提下，才宣称「在所测场景领先」；未实测项一律写「未测」，不得用离线演示成绩冒充实测对比结果。
- **每版本交付物统一口径**：原包名可覆盖升级 APK（`adb install -r`）、测试清单、Room 迁移验证、Lint 结果、关键路径截图、已知限制、回退步骤（注明跨 Room 版本不可直接降级覆盖）；**演示、模拟服务（MockWebServer/合成响应）、真实 API、arm64 真机**四类结果必须分开列示。
