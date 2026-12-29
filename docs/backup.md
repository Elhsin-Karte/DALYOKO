# 三层备份、恢复与迁移说明

本文档说明 DALYOKO 8.6.1 的三层数据保护格式、恢复安全规则、跨版本边界与密码遗失后果。相关源码位于 `app/src/main/java/com/example/dalyoko/data/backup/`。

## 1. 三层备份范围对照表

| 数据类别 | 第一层：聊天备份 `.dalyoko` / `.dalyoko.enc` | 第二层：工作区备份 `.dalyoko-ws.zip` | 第三层：换机完整迁移 `.dalyoko-full.zip` |
|---|:---:|:---:|:---:|
| 聊天正文与全部分支消息树 | ✅ | ❌ | ✅ |
| 可读取的本地附件字节 | ✅（完整/部分如实标 `COMPLETE`/`PARTIAL`） | ❌（仅工作区目录内文件） | ✅（随附件表与本地文件） |
| 固定事实、手动引用、检查点元数据 | ✅ | ❌ | ✅ |
| 试做谱系 `trial_groups`/`trial_branches` | ✅（可选表备份与同构映射） | ❌ | ✅（全表导出） |
| 工作区文件（如实验报告 `.docx`） | ❌（状态卡明确提示未纳入数量） | ✅ 全部普通文件 | ✅ 全部普通文件 |
| 文件操作/回滚记录、任务执行历史、定时任务 | ❌ | ❌ | ✅（全部用户表导出） |
| 费用账本与预算池 | ❌ | ❌ | ✅（全部用户表导出） |
| A/B 试做状态与快照等非消息表 | ❌（仅谱系表） | ❌ | ✅（全部用户表导出） |
| 应用偏好 | ❌ | ❌ | ✅ 仅明确白名单内的非敏感偏好 |
| API Key / Keystore 密钥材料 | ❌ 永不导出 | ❌ 永不导出 | ❌ 永不导出（恢复后需重输 Key） |
| 密码保护 | 可选 PBKDF2 + AES-GCM（`.dalyoko.enc`） | 未内置密码（可用压缩工具外部加密保管） | 未内置密码（换机场景文件大，请保管好文件） |
| 跨数据库版本兼容 | ✅ 设计为跨版本聊天恢复（沿用 `.dalyoko` 校验协议） | 与 Room 无关（纯文件目录） | ❌ 要求 `roomDbVersion` 与本机相同（当前 v11）；跨版本请用第一层聊天备份 |

## 2. 各层恢复规则与防破坏机制

### 第一层：聊天备份（`DalyokoBackupEngine` + `DalyokoBackupCrypto`）

- 单 Room 事务一致性快照读取所有表，避免多张表时间点不一致。
- 附件先复制到暂存副本并核对前后长度稳定，计算流式 SHA-256，blob 按内容哈希命名 `blobs/<sha256>.bin`；清单 `checksums.json` 覆盖每个条目。
- 写入最终位置后**回读目标字节并核对 SHA-256**，通过后才刷新 `BackupHealthStore`（上次成功备份时间/计数/是否加密）。
- 两种恢复模式：
  - `MERGE_ORIGINAL_IDS`（合并到现有记录）：相同 ID 且内容一致跳过；相同 ID 内容不同生成新分支节点 ID **保留双方版本**，不静默覆盖已有消息。
  - `INDEPENDENT_COPY`（恢复为独立副本）：所有会话/消息/附件/引用/检查点/试做谱系 ID 通过映射表重新生成；嵌套 JSON 中的 `sourceMessageIds`、`sourceBranchLeafId`、附件 ID 等全部重映射且不回退旧 ID；`remoteFileId` 清除避免跨环境错误复用。
- 恢复前 G03 严格校验拒绝：跨表重复 ID、跨会话或悬空引用、检查点附件跨会话、摘要来源缺失/跨会话、manifest 计数不符、SHA-256 不符或 `PARTIAL` 未声明异常。

### 第二层：工作区文件备份（`WorkspaceBackupEngine`）

- **导出**：64 KiB 流式读取文件与计算 SHA-256；先在目标同目录写 `<name>.partial-<uuid>.tmp`，打包完成后用 `verifyWorkspaceBackup` 回读压缩包内每个文件条目核对 SHA-256 与长度；通过后再替换目标文件。
- **旧备份保护替换**：若目标路径已有旧备份，先把旧备份 rename 为 `.bak-<uuid>` 暂存，再把已验证临时文件 rename 到目标路径；若重命名失败立即把 `.bak` 改回原目标文件。绝不在新文件验证前删除旧文件。配额不足（含 `simulateQuotaBytes` 测试）时删除 `.partial` 临时文件，旧目标 SHA-256 保持不变。
- **恢复**：只恢复到**不存在或为空的目录**（非空目录直接拒绝，不碰任何已有文件）。先在同级 `<target>.partial-<uuid>` 目录落盘并逐文件核对 SHA-256（且检查 canonical path 必须在暂存目录内，拒绝 `../` 路径穿越与符号链接/盘符/反斜杠/控制字符路径），全部通过后再 rename 为目标目录；任何失败删除暂存目录。

### 第三层：换机完整迁移（`FullMigrationEngine`）

- **一致性拆分**：数据库表在一个快速 Room 只读事务内导出为 JSON（类型编码：`null` → JSON null、整数/浮点原样、文本原样、BLOB 编码为 `{"__blob":"<base64>"}` 对象避免与文本冲突）；事务提交后再流式写入工作区文件条目（避免为慢 IO 长时间持有数据库事务锁）。文件流式写入时核对前后文件长度未变，若导出期间文件被外部修改导致长度变化则整次导出失败。
- **完整性校验**（恢复前必做）：
  - `roomDbVersion` 必须等于本机 `DALYOKO_DATABASE_VERSION`（当前 11）；不同版本给出明确提示并建议改用第一层聊天备份；
  - 表名与列名必须存在于本机 `PRAGMA table_info`，每行字段不得含未知列，主键值组合不得重复，表行数与清单 `tables` 计数一致；
  - `messages` 的 `parentId` 非空时必须存在于同一会话内（跨会话引用、悬空引用、父链环全部拒绝）；
  - 工作区每个文件条目在 zip 中读取流式计算 SHA-256 并与清单比对；
  - 偏好键必须在固定白名单集合内（不含 `provider_profiles_json` 与任何 Key）。
- **恢复到目标的安全前提**：目标数据库的 `conversations/messages/agent_runs/send_snapshots/queued_sends/scheduled_tasks` 全部为空，且目标工作区目录不存在或为空目录。任一不满足立即拒绝，目标保持原样。
- **执行顺序与回滚**：先把工作区文件安全恢复到空目标目录（内部暂存原子 rename），再在单个 Room 事务内执行表导入（`PRAGMA defer_foreign_keys = ON` 延迟到提交检查外键、`CONFLICT_ABORT` 绝不覆盖冲突行），在事务内完成行数核对与 `PRAGMA foreign_key_check`（若有外键违规抛异常回滚整个事务）。若数据库导入失败，删除刚恢复到空目录的工作区文件恢复原空状态。全部成功后才写入白名单偏好（演练模式可关 `applyPreferences = false`）。
- **防自动重跑（换机安全关键）**：事务内强制把非终态状态重置为不会自动执行的状态：
  - `agent_runs` 的 `RUNNING`/`WAITING` → `INTERRUPTED`；
  - `send_snapshots` 非 `CONSUMED`/`CANCELLED`（含 `QUEUED`/`ADMITTED`/`PREPARED`）→ `PAUSED`（`ChatQueueDrainer` 遇到 `PAUSED` 队首即停止排空）；
  - `scheduled_tasks` 非 `COMPLETED` → `PENDING_CONFIRM`。
  - 应用启动/迁移后即使有队列行存在，也必须由用户核对环境、模型与费用后手动确认执行，**绝不自动重跑扣费或重复修改文件**。

## 3. 密码与隐私注意事项

- 密码加密使用 PBKDF2 派生密钥 + AES-GCM 认证加密，密码最少 8 位；导出界面要求两次输入一致并在导出前明确说明**密码遗失无法找回**。
- 备份文件若包含用户粘贴进聊天正文的密钥、实验原始数据或私人信息，未加密 `.dalyoko` 可被任何拿到文件的人解压读取；建议使用密码加密 `.dalyoko.enc` 或在导出前用「选择导出会话」排除敏感会话。
- 失效固定事实标记按本机 pin ID 存在 DataStore 中，不随备份导出；独立副本/完整迁移恢复后固定事实行按新环境策略生效（独立副本生成新 pin ID，默认有效；完整迁移恢复同 ID 行但失效偏好键不在白名单内，故也默认有效）。
