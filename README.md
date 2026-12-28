# DALЁKO（DALYOKO）

DALЁKO 是一款运行在 Android 手机上的原生个人 AI Agent 工作台，使用 Kotlin、Jetpack Compose 和 Room 构建。它把多服务商聊天、长对话分支、工具调用、权限审批、工作区文件和任务记录放在同一个本地应用里，不要求电脑常开。

当前源码基线：**V5–V8 已全部实现 + V7.2–V8.3 数据完整性、执行一致性、文件恢复与上下文可靠性加固版**（**Room v11**，2026-12-28 北京时间；含 V5–V8 全部能力、V8.1/V8.2 验收与执行环境一致性加固，以及 **V8.3 合并落地评审建议的 V8.3/V8.4/V8.5 全部 19 项新 Bug 修复**（Bug 42 在 V8.2 已修并补防回归）：回滚快照+操作记录原子事务、严格工作区解析禁回退默认目录、单文件回滚立即持久化与幂等重试、快照原始 SHA-256/长度校验、全文件哈希预览、新建文件禁恢复空副本并支持另选目录导出；最近完整轮助手回复与工具结果保留、长消息滑窗全覆盖分段与关键词-正文一致、110 万字级无中段省略分层摘要、预览与生成共享显式引用、负减少率显示「预计增加」、16 段硬上限三层拦截、演示本地摘要 0 模型调用统计；自检扩至 8 维度（跨会话父节点、O(n) 迭代环路检测、快照哈希深度/快速模式、一致性读事务）；新增 **`.dalyoko` 完整备份与验证恢复**（不含密钥、SHA-256 全条目校验、原子替换保护旧备份、合并/独立副本两种模式）与 **v7–v10→v11 跨版本迁移矩阵**）。**Room 由 v10 非破坏升级至 v11（`MIGRATION_10_11` 可空列与回填），一旦升级 v11 的设备不可直接降级覆盖装回 v10/v9 旧包**。功能全景见 [FEATURES-VS-DSH-GO.md](FEATURES-VS-DSH-GO.md)，最新报告见 [REPORT-V8.3-ROLLBACK-CONTEXT-BACKUP.md](REPORT-V8.3-ROLLBACK-CONTEXT-BACKUP.md)（其余 `REPORT-*.md` 在根目录）。

## 已有能力

- DeepSeek 官方、OpenAI 兼容和 Anthropic Messages API 接入，可添加多套服务商配置，API key 独立加密保存。
- SSE 流式回复、思考过程、Token 用量、插话、停止、排队发送和打断后立即发送。
- 非破坏性消息树：编辑提问、重新生成、从历史节点继续、分支图、同级切换和分支差异对比。
- DeepSeek 官方导出 v3 ZIP 导入：索引预览、搜索、选择性导入、重复副本、缺失附件 REPAIR。
- Markdown、代码高亮、离线 KaTeX 公式、图片预览、导出 Markdown 和全局历史搜索。
- 原生文件工作区：`files_list`、`files_read`、`files_write`、`files_edit`、终端、网页抓取、打开链接和分享文本。
- 聊天、计划、执行三种权限模式；工具审批、结构化提问、计划退出审批和按站点网络授权。
- 文件写入前快照、哈希校验、冲突保护回滚、按轮回滚和恢复为副本。
- 任务记录、步骤、等待审批、停止、分类筛选和只读子代理。
- 人民币预算与费用账本：发送前估算、任务/日预算、预留与结算、缓存/思考用量和按服务商量价。
- 可编辑上下文：固定事实、消息引用、最近轮次、按需附件、工具组、选段摘要、缓存复用和原文跳转。
- 应用级持久队列、草稿恢复、启动时状态核对；未知结果不会自动重跑。
- V7 分支试做：A/B 共享预算、独立文件沙盒、行级增量、按段采用、冲突预览、采用撤销和结果卡。
- 文档工坊：Markdown、DOCX、PDF、CSV 等本地文档编辑、预览和导出。
- 设备桥接工具与设备操作规划（需要用户显式授权或外部桥接条件）。
- 离线演示 Provider，无需 API key 或网络即可体验流式、Markdown 和工具审批。

## 构建

前置条件：

- JDK 25（Android Studio 自带的 JBR 可以使用）
- Android SDK，compileSdk/targetSdk 37
- Android 8.0（minSdk 26）或更高版本的设备/模拟器

Windows PowerShell：

```powershell
$env:JAVA_HOME = 'D:\Program Files\Android\jbr'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat :app:assembleDebug
```

产物位于 `app/build/outputs/apk/debug/app-debug.apk`。

常用验证：

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:connectedDebugAndroidTest -PisolatedTest=true
.\gradlew.bat :app:lintDebug
```

`-PisolatedTest=true` 会使用独立的 `com.example.dalyoko.validation` 包名，避免覆盖已经安装的个人应用和数据。离线环境需要预先缓存依赖；不要提交 `local.properties` 或构建缓存。

## 数据与安全

- API key 由 Android Keystore 加密，按服务商独立存储，不写入源码、Git 或日志。
- 工作区位于应用私有目录 `filesDir/workspace`，文件工具只接受工作区内的相对路径。
- 聊天记录、审批记录、任务步骤、预算账本、文件快照、发送快照和分支试做记录保存在本地 Room 数据库。
- 默认使用最小权限：普通聊天不下发工具；终端默认关闭；文件写入、Shell 和设备操作需要审批。
- 测试使用 MockWebServer、合成 Provider、合成对话 ZIP 和离线演示模式，不依赖真实私聊或付费 API。
- V7 的测试和走查使用合成数据；真实付费 API 和 arm64 真机未由自动化验证。

## 仓库范围

本仓库保存 DALYOKO 应用源码、构建脚本、测试和项目文档。以下内容有意不纳入版本控制：

- `build/`、`app/build/`、Gradle/IDE 缓存和 APK；
- `phone-engine/` 中的本机 DSH 试验材料（约 1.8 GB，包含临时下载的 Node/DSH 依赖）；
- 真实聊天导出包、截图、工作区文件、日志和任何 API key。

`phone-engine/` 中的实验只属于本机上机验证记录，不能代表当前基础 APK 已经集成 Node/Linux/DSH。

## 验证状态

V5–V8 + V7.2–V8.3 加固版（Room v11）验证记录：

- JVM 单元测试：**248 项（45 个测试类），0 失败、0 错误、2 项既有条件跳过**（含差异穷举 4,761 对 + 随机 5,000 对往返、2,000 对冲突不改原件等性质测试、预算对账/深 JSON/CSV/HTTP 上限测试，以及 V8.3 上下文完整性 8 项纯 JVM 测试）；
- 隔离包设备仪器测试：干净全量 **247 项全部通过（0 失败、0 错误、0 跳过）**（Pixel 7 API 36，Android 16，x86_64 模拟器，2 GB RAM / 2 核），迁移测试 `DatabaseMigrationTest` **10/10** 与 `MigrationMatrixInstrumentedTest` **5/5** 合计 **15/15** 通过（覆盖 v1–v10 各起点升 v11、原始哈希回填与重复启动幂等）；
- Lint：**0 Error**（40 Warning、1 Hint，与既有精确基线一致，本轮改动零新增警告）；
- Room 非破坏升 **v11**（`MIGRATION_10_11` 仅 `ALTER TABLE` 可空列与回填 `originalSha256`/`originalSizeBytes`，无破坏性回退）：模拟器正式包未覆盖仍是旧版，正式库实测仍 `user_version=10` 且 26 会话、141 消息、39 条运行记录零变化；**源码升级装机后 Room 会升至 v11，此后设备不可直接降级覆盖装回 Room v10/v9 旧包**；
- TDD 证据：V7.2–V8.2 各轮均先红后绿；**V8.3** 在写桩后实测 **27 个新测试方法修复前红灯**（JVM 8/8 全红在业务断言 + 设备 19 个目标测试全红，另 3 项防回归守卫先通过），修复后全绿；另覆盖评审第五节全部 8 类故障注入表与 3 类备份篡改/配额耗尽注入；
- **APK 约定**：日常更新默认不打包不装机，用户明确说「打包」时才构建归档。按用户 2026-12-28 要求已打包正式包（仅归档、未安装）：`D:\Android\DALYOKO\app\build\manual\overnight-2026-12-25\DALYOKO-v8.3-room11.apk`（Room v11，包名 `com.example.dalyoko`，大小 24,372,571 字节，SHA-256 `71cd9e5aafeec3a25f2a4ec814d0982a0ec32fef61f6fcee09b7fe21d95849df`，签名证书与既有正式留档一致可直接覆盖安装；旧留档 `DALYOKO-v7.2.1-room10.apk` 为 Room v10，设备升 v11 后不可降级覆盖装回）；
- 全部验证使用合成数据、离线演示、假 Provider 或 MockWebServer（仅 JVM），未调用真实付费 API；arm64 物理真机未由代理测试。

详细报告见根目录 `REPORT-V8.3-ROLLBACK-CONTEXT-BACKUP.md`（上一轮报告 `REPORT-V8.2-EXECUTION-AND-MEMORY.md`）；证据日志保留在本机 `app/build/manual/overnight-2026-12-25/`，不纳入 Git。

## 已知边界

- 当前验证主要在 x86_64 Android 模拟器上完成；真实付费 API 和 arm64 真机验证需要另行授权和测试。
- 基础 APK 保持轻量，不捆绑完整 Ubuntu、Node.js 或 DSH 引擎。
- 回滚覆盖 `files_write` / `files_edit`；终端、外部进程或用户手动编辑造成的改动不在快照范围内。
- 分支试做使用行级 LCS 差异；冲突确认后的宽松合入可能产生位置偏移，默认路径会拒绝静默覆盖。
- V7 试做闭环在自动化中使用合成执行器验证；真实双分支模型调用和真机表现需要用户自行验证。
- 手机端真实 DSH、MCP 客户端、插件市场和 `phone-engine/` 集成仍属于后续版本范围。

## 第三方资源与许可证

- `app/src/main/assets/katex/` 包含 KaTeX 0.16.22 的本地资源，遵循其 MIT 许可证，见该目录中的 `LICENSE`、`provenance.json` 和 `assets-sha256.txt`。
- 其余依赖由 Gradle 声明并遵循各自许可证。
- 本仓库项目自身的开源许可证尚未选择；公开或再分发前请先补充 LICENSE。
