# 已知限制与未验证边界（`docs/known-issues.md`）

本文集中列出当前版本明确未覆盖或受环境/设计边界限制的事项，避免与已通过的离线测试结论混淆。课程最终验收数字以 `README.md` 5.3/5.4 节与 `docs/reports/RELEASE-8.6.2-verification.md` 第 1–2 节在对应干净验证代码提交上的实测结果为准。

## 1. 外部服务与设备矩阵边界

- **真实付费模型 API 未自动化实测**：自动化测试全部使用离线假 `ModelProvider` 或 `127.0.0.1` 回环 HTTP 服务；真实 DeepSeek/Anthropic/OpenAI 兼容服务商的流式分片、文档解析计费与缓存命中率需要使用者本人填入 API Key 并明确授权后验证（步骤见 `docs/provider-compatibility.md`）。
- **ARM64 真机矩阵与复杂系统场景未覆盖**：全量仪器测试在 x86_64 Android 模拟器（API 36，`swiftshader_indirect` 软件渲染）完成；多台 ARM64 真机差异、锁屏长保活、切网、OTA 升级与厂商后台限制未做矩阵测试。
- **冷/温启动参考目标在模拟器上未达标**：模拟器冷启动 `TotalTime` 与温启动实测值高于评审参考值（具体实测见报告 5.4 节），已如实标注未达标；需真机与 Baseline Profile 复测。
- **GitHub Actions 未在云端执行**：推送 token 无 `workflow` scope，工作流文件保存在 `ci/android-ci.yml` 而未放入 `.github/workflows/`，仓库不展示 CI 通过徽章。

## 2. 数据格式、Schema 子集与容量保护边界

- **工具参数 JSON Schema 为明确子集**：支持 `type`（含联合数组与 `null`）、`nullable`、`required`（要求键存在，`null` 由类型决定）、`properties`、`items`、`enum`、`minLength`/`maxLength`（Unicode 码点计数）、`minimum`/`maximum`（`BigDecimal` 精确比较）、`additionalProperties`（布尔或子 schema，含嵌套递归）；不支持 `$ref`、`oneOf`/`anyOf`/`allOf`、`pattern`、`format` 等完整规范关键字，schema 自身损坏时按 fail-closed 拒绝工具执行。
- **附件类型与大小约束**：非演示且非 DeepSeek 服务商仅允许图片附件（在进入停止原任务流程前预检拦截）；单草稿附件导入上限 32 MiB，试做基准单文件上限 4 MiB、文件数上限 200、基准累计上限 32 MiB。
- **试做结果持久副本累计上限 32 MiB**：当试做新增/修改文件总量超过 32 MiB 时，超出部分的差异记录（文本分段/变更元数据）仍写入 `trial_file_changes`，但超额的完整二进制文件副本不再写入 `branch-files/` 持久目录并记入跳过说明，以限制堆内字节数组占用；需要大额二进制成果请分批试做或直接在沙盒导出。
- **回滚查询优化未新增物理联合索引**：`file_operations` 保持原有 `runId` 单列索引与 Room v11 schema 不变（Room 对索引集合做精确校验，改索引必须升库迁移）；回滚在单次全量拉取后按路径在内存分组，并用 `PRAGMA data_version` 监测跨连接写入失效后重读，消除逐文件 `SELECT` 扫描。超大工作区端到端回滚仍受文件写入、SHA-256 校验与逐文件事务 I/O 时间支配。
- **快照单文件 4 MiB 上限**：文件快照与试做单文件超过 4 MiB 时明确跳过或拒绝无保护覆盖，不回退到默认工作区。

## 3. 备份、迁移与长期架构规划

- **备份加密与恢复环境**：未加密的 `.dalyoko`、`.dalyoko-ws.zip`、`.dalyoko-full.zip` 均为明文（仅第一层支持密码加密 `.dalyoko.enc`）；第三层完整迁移仅支持同 Room 版本（v11）的空库/空默认工作区恢复，恢复后非终态队列任务强制转待确认/暂停绝不自动重发扣费。
- **第三层不完整恢复保护**：跨存储替换若中断且无日志，`RESULT_REVIEW` 保留现场；若旧目录或暂存目录全部不可验证，恢复不会谎称已回到旧版本，而是保留日志、数据库现场与目录现场等待人工核对。
- **后续规划（见 `ROADMAP.md`，未冒称已实现）**：项目空间 `Project`、分支书签/命名、定时自动备份与轮换、`BiometricPrompt` 应用锁、向量检索与 `ChatViewModel`/UI 大拆分、Run Inspector 运行审计页、离线回放平台与统一崩溃恢复中心。
- **扩展中心（第 7 节）边界**：离线内置技能扩展中心在独立分支 `feature/skill-marketplace` 单独开发、验证与试用，未合并进课程评阅 `main`；第 8 节插件工坊（做成技能）、在线市场、本地导入与 DSH Format 1 桥接均未在本分支实施。
