# 参与开发指南（CONTRIBUTING）

感谢参与 DALYOKO。本项目是本地优先的 Android 个人 AI Agent 工作台，数据完整性与费用安全优先级高于新功能数量。

## 1. 开发环境

- JDK 25（推荐 Android Studio 自带 JBR；本机实测 OpenJDK 25.0.3）。
- Android SDK Platform 37（`compileSdk = 37`、`targetSdk = 37`），Build-Tools 37；`minSdk = 26`。
- 项目自带 Gradle Wrapper（Gradle 9.6.0）、AGP 9.4.0、Kotlin 2.2.10、KSP 2.3.6。
- 根目录新建 `local.properties`（已 gitignore，**不要提交**）：写入 `sdk.dir=...`。
- Windows 请将仓库放在短路径下（如 `D:/projects/dalyoko`），避免路径超过 260 字符导致构建报 `Invalid file path`。

## 2. 构建、测试与 Lint

```powershell
# JVM 单元测试（纯桌面 JVM）
.\gradlew.bat :app:testDebugUnitTest

# 静态检查（提交要求 0 Error）
.\gradlew.bat :app:lintDebug

# Debug / Release 编译
.\gradlew.bat :app:assembleDebug :app:assembleRelease

# 隔离包仪器测试（包名 com.example.dalyoko.validation，与正式包共存不覆盖正式数据）
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest -PisolatedTest=true
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

### 仪器测试隔离纪律（非常重要）

- 历史教训：多个测试类在同一进程或不清磁盘数据的连续进程中运行，若某个类崩溃导致 `finally` 未执行，持久化 DataStore（如 `demo_mode_enabled`）与共享 `files/workspace` 状态会泄漏给后续测试类，造成看似随机失败。
- **全量逐类执行标准做法**：测试前 `./gradlew.bat --stop` 释放主机内存，然后对每个顶层测试类执行：
  1. `adb shell pm clear com.example.dalyoko.validation`（**只允许带 `.validation` 后缀的隔离包名**，绝不对 `com.example.dalyoko` 正式包执行 `pm clear` 或卸载！）；
  2. `adb shell am instrument -w -r -e class <FQCN> com.example.dalyoko.validation.test/androidx.test.runner.AndroidJUnitRunner`；
  3. 保存原始输出日志并核对 `OK (N tests)` 与无 `FAILURES!!!`/`Process crashed`。
- 测试自身仍应自包含：显式设置依赖的开关（如 `demoMode`）并等待状态流生效，不依赖默认值恰好等于期望。
- Compose UI 测试：`createComposeRule()` 每个测试只调用一次 `setContent`（用状态变量切换内容）；关闭数据库前先把状态切为不渲染、`waitForIdle` 并清理 ViewModelStore，避免异步 Flow 查询已关闭库。

## 3. 架构与改动硬约束

- **数据库版本与迁移**：Room 当前为 **v11**。除非确有必要且配套完整非破坏迁移与迁移矩阵测试，否则优先不改表结构（例如本轮固定事实失效开关通过 DataStore 持久化，而非给表加列破坏 v11）。严禁使用破坏性迁移清空用户数据。
- **零随意新增依赖**：优先使用 JDK / Android 框架自带能力（如 `java.util.zip`、`javax.crypto`、Room、DataStore）与现有依赖（Compose、OkHttp、kotlinx-serialization）。新增依赖须说明理由、许可证与体积/安全成本。
- **包名与签名**：正式 `applicationId` 为 `com.example.dalyoko`，隔离测试包名为 `com.example.dalyoko.validation`（通过 `-PisolatedTest=true`）。**绝不为了「干净安装」随意更换正式包签名要求用户卸载重装**——签名变更会破坏覆盖升级并导致数据丢失风险。签名与版本规则详见 `docs/release.md`。
- **API Key 与网络安全**：代码、测试、文档、日志、备份包中**绝不写入真实 API Key**。自动化测试不调用真实付费模型 API（只用假 `ModelProvider`、MockWebServer 或 `127.0.0.1` 回环服务器与合成文件）。自定义服务商 baseUrl 强制 HTTPS（测试回环除外）。
- **数据不变量**：
  - `messages.parentId` 指向同一会话内的消息（试做跨会话来源走 `trial_groups`/`trial_branches` 谱系表 + 上下文前缀注入）；
  - 备份替换遵循「新备份完整写入并回读校验成功前，旧备份必须可恢复保留」；
  - 恢复后的非终态任务一律进入中断/暂停/待确认状态，绝不自动重跑扣费；
  - 删除会话保留费用账本记录。

## 4. Git 与提交规范

- 提交信息用简短英文或中文概括「改了什么、为什么」，建议带模块前缀（如 `fix(queue): ...`、`feat(backup): ...`）。
- 不把 `local.properties`、`*.keystore`、密码、Token、`app/build/` 本地产物或私人聊天数据提交进仓库。
- GitHub Actions 工作流文件位于 `ci/android-ci.yml`（因部分 API 推送凭据缺少 `workflow` scope，启用方法见 `ci/README.md`）；不要误以为它在 `ci/` 时云端 Actions 已经在运行。

## 5. 提交前自检清单

- [ ] `:app:testDebugUnitTest` 全绿（核对 XML 计数而非仅看退出码，避免编译失败残留旧绿 XML）。
- [ ] `:app:lintDebug` 0 Error。
- [ ] 新增逻辑有正常、边界与异常测试；涉及严格预算/恢复安全的有原始计数或哈希断言。
- [ ] 涉及 UI 的改动在隔离包模拟器上跑过对应 Compose 测试。
- [ ] 数据库如需改动版本号，已补非破坏 Migration 与 `DatabaseMigrationTest` / `MigrationMatrixInstrumentedTest`。
- [ ] `git diff --cached` 无密钥、无私密路径配置、无 `.github/workflows` 意外变更。
