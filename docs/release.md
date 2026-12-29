# 版本管理、签名与发布规范

本文规定 DALYOKO 的版本号、包名、签名与发布检查要求，目标是让普通用户能分清自己安装的版本，并且**安全覆盖升级不丢数据**。

## 1. 版本号与包名

- `applicationId`：正式包固定为 `com.example.dalyoko`（不得随意更换，包名变更等于另一个独立应用，无法覆盖原数据）。
- 隔离测试包：`com.example.dalyoko.validation`（构建加 `-PisolatedTest=true`），与正式包在同一台设备共存，用于所有自动化与日常体验测试。
- `versionName` 采用明确的语义化版本（当前 `8.6.1`），与应用详情页「版本」一致展示，不再出现长期停留在 `1.0` 导致用户无法分辨构建的情况。
- `versionCode` 为单调递增整数：每次公开发布必须严格大于上一公开构建（当前 `80610`，高于旧公开包 `1` 与上一版 `80600`）。
- 应用内可见版本信息：`AppBuildInfo` 在欢迎页/设置中显示 `versionName`、`versionCode`、Git 短 SHA（干净 `git archive` 无 `.git` 时显示 `unknown`，属正常回退）、构建日期与 Room 数据库版本（11）。

## 2. 签名策略与覆盖升级铁律

- **Android 版本先后判断看 `versionCode`，覆盖安装看签名证书一致**：签名不同则系统拒绝覆盖安装（报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` 或签名冲突），若用户卸载重装会丢失全部未备份聊天与数据。
- **铁律：绝不随意更换正式包签名并要求老用户卸载重装。**
  - 当前历史公开包（如 GitHub Release `v8.3-room11`）及既有本机正式构建均使用本机 debug 证书（`~/.android/debug.keystore`）签名。
  - 在迁移到正式专用 Release keystore 之前，面向现有用户的升级构建必须保持与该既有证书**完全相同的证书指纹**，才能支持 `adb install -r` 或手机点击安装直接覆盖升级。
  - `app/build.gradle.kts` 当前 Release 签名逻辑：若环境变量 `DALYOKO_RELEASE_STORE_FILE` / `DALYOKO_RELEASE_STORE_PASSWORD` / `DALYOKO_RELEASE_KEY_ALIAS` / `DALYOKO_RELEASE_KEY_PASSWORD` 四个全部设置，则使用 `release` 签名配置；任一缺失时回退使用 `debug` 签名配置（用于本地 Release 编译验证与同签名内测分发）。仓库中**绝不提交任何 keystore 文件或密码**。
- **未来迁移到专用 Release keystore 的正路**：
  - 生成长期专用 keystore 并做多份离线安全备份（密码管理器/离线介质），记录证书 SHA-256 指纹；
  - 对 Android API 28+ 评估 `apksigner` **密钥轮换（key rotation / lineage）**，或先发布「原证书过渡版」让用户完成应用内完整加密备份后再引导迁移；不要在无迁移路径时硬切新证书。

## 3. Release 构建与本地交付检查清单

1. 代码测试全绿：干净树 JVM 全量（核对 XML 0 失败 0 错误）、隔离包仪器全量（逐类 `pm clear` + 独立进程）、`lintDebug` 0 Error、迁移矩阵全过。
2. 执行 `./gradlew.bat :app:assembleRelease`（正式包名、非 debuggable）。
3. 用 Build-Tools `apksigner verify --print-certs` 核验签名证书 SHA-256 指纹，与目标用户现有安装包/旧公开 Release APK 的证书指纹比对一致；用 `aapt dump badging` 核对包名、`versionCode`、`versionName` 与无 `application-debuggable` 标记。
4. 计算 APK 文件 SHA-256 并随安装说明交付。
5. 先做同签名覆盖安装测试（在隔离包上写入持久化标记 → `adb install -r` → 新进程读取验证保留）。

## 4. 以后公开发布 GitHub Release 的规范

（本轮按用户选择只在本地交付 APK 文件，未公开上传 Release。）

每次发布 GitHub Release 页面必须包含：
- 明确的 `tag`（与 `versionName` 对应，如 `v8.6.1`）与目标 commit SHA；
- **升级说明**：本版本变更摘要、数据库版本（Room 11）、是否支持直接覆盖上一公开版本；
- **已知问题与未验证边界**（例如真实付费 API 矩阵与 ARM64 真机测试覆盖范围如实列出）；
- **APK 文件 SHA-256 校验值**与**签名证书 SHA-256 指纹**，提醒老用户不要卸载旧版而是直接覆盖安装；
- APK 附件本身（建议同时附带旧用户数据备份指引链接 `docs/backup.md` 与隐私说明链接 `PRIVACY.md`）。

## 5. 升级失败后的数据恢复方案

- 若覆盖安装前用户已导出 `.dalyoko`（或密码加密 `.dalyoko.enc`）与 `.dalyoko-ws.zip`：
  - 聊天可在新版本内通过「设置 → 备份与恢复」选择「恢复为独立副本」安全导入，不覆盖现有数据；
  - 工作区文件可从 `.dalyoko-ws.zip` 恢复到全新目录后重新关联；
  - 若是换机且在新安装的全新空环境中，可用 `.dalyoko-full.zip` 完整迁移恢复（API Key 需重输，任务恢复为待确认不会自动扣费）。
- 若系统提示「签名冲突」：**立即停止，不要卸载已有应用**；先确认是否拿错了不同证书签名的包，再通过原证书构建的包覆盖安装。
