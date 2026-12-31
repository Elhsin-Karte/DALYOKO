# DALYOKO V8.6.2 发布验收与实测报告（离线 / 模拟器口径）

- 产品版本：`8.6.2`（`versionCode = 80620`），Room 数据库版本：`11`（未升版、无破坏性迁移）。
- 代码与独立文档提交：`37638ad574ee51a7cfc8b14951cefee7aba5a7e1`（`app/` 源码树 Git SHA：`eaa0c198911fae4e8683a611f40545698acaca59`）。
- 本文件所有数字均来自磁盘真实测试 XML、`summary.json`、仪器测试原始日志或 `am start -W` 原始输出，未手填、未把评审参考目标当成实测结果。
- 测试边界：全程未调用任何真实付费模型 API，未读取或使用用户 API Key；模型交互验证均使用离线假 `ModelProvider` 或 `127.0.0.1` 回环 HTTP 服务。所有清数据测试只对隔离包 `com.example.dalyoko.validation` 执行，正式包 `com.example.dalyoko` 未被安装、覆盖或 `pm clear`。

## 1. 干净树构建（无构建缓存）

- **干净树构建结果（`git archive` 导出代码提交 `37638ad574ee51a7cfc8b14951cefee7aba5a7e1` 到 `D:\tmp` 独立短路径目录，禁用构建缓存）**：`:app:testDebugUnitTest :app:assembleDebug :app:assembleRelease :app:lintDebug` 全部通过（完整覆盖评审要求的 `assembleDebug` + `testDebugUnitTest` + `lintDebug` 三项，另加 `assembleRelease`），Gradle 退出码 **0**，任务执行计数实测 `105 actionable tasks: 105 executed`（非缓存跳过）。Debug APK 生成=True，Release APK 生成=True（**未安装或导出任何正式包作为交付物**）。
- **JVM 单元测试（干净树 XML 统计）**：共 **356** 项，失败 **0**、错误 **0**、跳过 **2**（测试套件 XML 文件 72 个）。
- **Android Lint（干净树）**：**0 Error** / 34 Warning / 3 Hint。
- **验证后清理与证据副本**：`D:\tmp` 临时干净目录已用扩展路径前缀安全删除；干净树 JUnit XML 与 Lint XML 副本已复制保存到本地验收证据目录（`clean-jvm-xml-862/`、`clean-lint-results-debug-862.xml`、`clean-archive-862-build.log`）。

## 2. 全量隔离仪器测试（每类 `pm clear` + 独立进程）

- **覆盖范围**：从 `app/src/androidTest` 自动枚举全部含 `@Test` 的顶层测试类，共 **107 个测试类**，源码 `@Test` 声明注解总数 **479**（脚本按源码字符偏移归属校验未归属注解数 = 0）；最终通过类覆盖的测试方法数 **479**，最终通过类内 `OK` 计数合计 **479**。
- **首轮结果（每类前 `pm clear com.example.dalyoko.validation` 且断言 `Success` + 独立 `am instrument` 进程，模拟器使用软件渲染 `-gpu swiftshader_indirect`）**：首轮一次通过 **106/107** 个测试类；首轮累计执行 479 项，通过 478 项。
- **首轮未一次通过类与独立复跑（如实记录，绝不把复跑通过写成首轮全过）**：首轮有 **1** 个类未一次通过，在全部首轮结束后对每个未通过类再次 `pm clear` 并在全新独立进程中复跑 1 次；复跑通过 **1/1** 个，最终覆盖通过 **107/107** 个测试类。
  - `AgentApprovalUiInstrumentedTest`：首轮 ok=False（通过 1/2，进程崩溃标记=False）→ 复跑 ok=True（通过 2/2）
- **执行环境说明**：模拟器 Pixel_7_API_36（x86_64 API 36，2 GB RAM，4 vCPU，宿主 20 核）固定使用软件渲染 -gpu swiftshader_indirect -noaudio；已关闭动画与后台自动同步并等待负载收敛（开跑前 loadavg=0.65 0.21 0.25 1/3043 16516）；每类前 pm clear 隔离包并独立 am instrument 进程，且运行器带 SystemUI ANR 弹窗自动恢复、负载保护（loadavg1>30 等待）、Popen 文件重定向、超时 taskkill /F /T 与 INSTRUMENTATION_ABORTED 识别。

### 首轮未通过类与复跑明细表

| 测试类 FQCN | 首轮 ok | 首轮通过/执行 | 首轮进程崩溃标记 | 复跑 ok | 复跑通过/执行 |
| --- | --- | --- | --- | --- | --- |
| `com.example.dalyoko.harness.AgentApprovalUiInstrumentedTest` | False | 1/2 | False | True | 2/2 |

## 3. 第三轮代码审查 N1–N6 与迁移边界复测闭环

### 5.8 第三轮代码质量审查（2026-12-29）N1–N6 与历史待验证项复测闭环

本轮审查基于 V8.6.1（`dced5e3`）静态阅读源码提出 N1–N6 与若干迁移边界/历史待验证项。项目先在未改业务代码上跑出真实 RED（JVM RED XML 与仪器 RED 原始日志均留档），再修复转绿。**关于「完整迁移在故障测试通过前应标为实验功能」**：故障注入测试覆盖漏表/凑行数包被拒、篡改哈希拒绝、跨版本拒绝、配额不足保旧备份、偏好写失败部分成功与重试、并发回滚外部文件保留、恢复后零自动运行；本 README 由脚本在全量套件所有测试类（含上述全部迁移故障测试类）通过后自动生成，生成时故障测试已通过。首次真实换机仍建议先用内置「在临时空库演练完整迁移恢复（不影响当前库）」按钮做一次预演。

| 编号 | 审查问题（未改代码复现结果） | 8.6.2 修复 | 验证证据（全绿） |
| --- | --- | --- | --- |
| N1 (P1) | 清单 `tables` 改为 `{}` 返回「完整迁移包校验通过」（仪器 RED 日志实证）；两表行数一增一减总数不变无法区分 | 清单表集合必须与全部用户表完全相等；逐表声明行数为非负整数且等于实际行数；`tables/` 与 `workspace/` zip 条目集合与清单完全相等（多余未声明文件也拒）；`workspaceFiles` 必填；主键非空不重复 | `V861MigrationRedReproInstrumentedTest`（RED→OK 3）、空源库包全 0 行声明导出/校验/恢复通过 |
| N2 (P1) | 偏好恢复被 `runCatching` 包裹且不看结果、吞取消异常 | 三态 `FullMigrationStatus`；偏好写失败或回读不一致返回 `PARTIAL_PREFERENCES_FAILED`（库与文件已导入保留）；新增 `retryFullMigrationPreferences` 与 UI「仅重试写入白名单偏好」按钮；取消异常向上传播；白名单值格式入包校验 | `V861ReviewFixesExtendedInstrumentedTest.n2PreferenceFailure...`（OK 5 之一），重试后值与源一致且表行数不变 |
| N3 (P1) | `collectFiles` 排除任意 `.partial-` 路径成分，`.partial-notes/a.txt` 与 `.partial-draft` 被静默跳过（RED `expected:<3> but was:<1>`） | 只排除目标文件与本次临时文件本身；用户 `.partial-` 前缀文件全部收录 | 第二层与第三层双引擎 3 文件逐字节恢复测试全过 |
| N4 (P2) | `bak.renameTo(target)` 返回值未检查，失败也报「已恢复原备份」 | 三次改名全部检查返回值并支持 `renameOp` 注入；区分 `STAGE_OLD_FAILED` / `REPLACED_ROLLBACK_RESTORED` / `REPLACED_ROLLBACK_FAILED`；回滚失败给出 `.bak` 完整可恢复路径且旧副本哈希仍可验证 | `WorkspaceBackupEngineReviewJvmTest` 三组改名序列测试 + 外层导出包装测试 |
| N5 (P2) | `listLeafSummaries` 每个叶调用重建 `HashMap` 的路径函数 | `buildBranchIndex` 只建一次只读索引，`reconstructBranchPathIndexed` 为每条路径单独维护 `visited` 集合；`compareBranches` 共享索引 | 5,000 叶星形树行为计数测试断言输入列表迭代建表次数 **== 1**，顺序/摘要/`isCurrent` 逐项一致；深链与成环节点测试通过 |
| N6 (P2) | 10 万行删至空仍建 100,001 行 DP 数组；回放同位置反复 `removeAt` 搬移后半段 | 纯插入/纯删除直接构建单段不调用 LCS DP；v2 段按原坐标升序一次顺序拼接（旧无行数组段保留原兼容路径） | 10 万行全删/删前 5 万/空串插 10 万逐字节正确；`TrialSegmentPropertyTest` 穷举 + 5,000 随机用例全过 |

**N6 同机 JVM 实测前后对比（如实记录，不预设加速倍数）**：

| 场景 | 分段计算耗时（前 → 后） | 整文件回放耗时 `applyAll`（前 → 后） | 正确性与输出规模 |
| --- | --- | --- | --- |
| 10 万行全部删除 | 40.307 → 42.939 ms | 501.102 → 16.234 ms | 1 段；逐字节回环与按段应用到基准均通过 |
| 删除前 5 万行 | 15.152 → 25.723 ms | 350.134 → 10.669 ms | 1 段；逐字节回环与按段应用到基准均通过 |
| 空串插入 10 万行 | 13.383 → 7.568 ms | 8.988 → 8.22 ms | 1 段；逐字节回环与按段应用到基准均通过 |

修复后混合多段规模实测（1 万 / 5 万 / 10 万行）：10k 行 compute 2.221 ms / applyAll 1.116 ms（峰值堆池使用 18.475 MB）、50k 行 compute 7.52 ms / applyAll 4.762 ms（峰值堆池使用 32.037 MB）、100k 行 compute 24.269 ms / applyAll 10.62 ms（峰值堆池使用 51.941 MB）（完整原始 JSON 保存于本地 `n6-segment-perf-before-fix.json` 与 `n6-segment-perf-after-fix.json`）。

**其他迁移 P1 边界修复实测**：
- **并发回滚不误删外部文件**：在工作区发布之后、数据库提交之前模拟外部写入 `unrelated.txt`、新增 `extra/keep.txt` 并修改迁移后的 `ok.txt`，再注入数据库失败——数据库事务回滚 0 行，未被外部改动的本次恢复文件（如 `sub/b.txt`）被清理，而外部新增/修改文件全部原样保留并在 `preservedFilesDuringRollback` 与提示中列出（绝不再整目录清空）。
- **空库判定覆盖账本等非默认数据**：只查 6 张表改为查**全部用户表**，仅放行系统预置默认工作区行（`id=default, name=默认工作区`；恢复事务内先移除该默认行再写入包内 `workspaces` 行，两个真实 `AppDatabase.build` 库间迁移无主键冲突）。目标库只残留 1 行历史账本（`usage_ledger_entries`）或用户自建工作区时均在写文件前拒绝并点名表名，原数据不动。
- **导出快照一致性**：数据库表在短事务内逐行流式写入每表临时 JSON 暂存文件（不把所有表 JSON 对象同时堆在内存），写 zip 前后核对工作区文件集合与长度/修改时间未变、写偏好转盘前核对白名单偏好未变；导出期间外部改文件或改偏好的故障注入测试均中止并保留旧目标包字节不变、无临时残留。
- **大表流式暂存回环**：5,000 条约 9 MB 消息正文导出→回读校验→空库恢复行数一致通过。

**审查「尚待验证的行为」逐项实测结论**：
- **重复文本与行边界（02–06、16）**：`A\nx\nA\n` 末个 A 改 B、`cat\nconcatenate` 仅改首行、`a\n\nb` 删空行、文件头插一行等 6 组在 JVM 上整文件与 `applySegmentsToTarget` 回环及反向撤销全部逐字节相等；`TrialSegmentPropertyTest` 小字母表穷举与 5,000 随机对全部通过（行级列表切片比较，从不做子串替换；歧义多候选位置拒绝写入）。**该项在当前代码上实测通过，非虚构 bug**。
- **文件撤销与预览（09、14、15）**：`bug09` 采用前持久化 PREPARED 记录、`ReliableFileUndoInstrumentedTest` 7 项（快照超限/DB 失败拒绝写、写前外改 CAS 拒绝、链式 preHash 冲突回滚等）全部通过；新增 3 MiB（>CursorWindow 2 MiB 且 <4 MiB 上限）二进制采用后撤销前像走磁盘 `before.bin` SHA-256 回读备份逐字节恢复；超过 4 MiB 快照上限的 8 MiB 文件明确跳过/拒绝采用并保留基线 SHA-256 不变（设计保护上限，绝不做无快照兜底盲写）。`FF FE 41 00` 非法 UTF-8/NUL 按段合入拒绝且原件不变，整文件二进制采用与撤销逐字节一致。
- **验收状态（11–13、19、22）**：仓库原有 `V81AcceptanceAndSearchIntegrationTest` 中 `bug11`（外部条件保存保留关键词/最小字数/失败计数区分）、`bug12`（缺关键词 PDF 不自动判通过、哈希绑定确认）、`bug13`（验收 JSON 损坏不降级并阻断重试提示）、`bug19`（重试熔断）、`bug22`（并发条件更新不被覆盖）在本轮回归中 **10/10 全部通过**。
- **检索与分页（17、18、21）**：`bug17`（检索扫描至 256 KiB 不被截在 64 KiB，覆盖 70 KiB 处关键词）、`bug18`（超长单行摘要居中匹配处并报告列号）、`bug21`（范围读取区分 EOF 与请求末端）全部通过；`filesGrepPaginatesWithinByteBudgetAndSkipsBinaryFiles` 分页游标通过。App 内**没有**带跨文件页码记忆的「上一页/下一页」UI 分页器，文件读取工具是按调用显式传偏移的无状态接口，因此不存在切换文件后残留旧页码的状态。
- **V8.1 补缺、分支与预算**：`V82FaultInjectionInstrumentedTest`（bug23 演示环境约束阻断、bug24 重试绑定原分支上下文等）12/12 通过，`V8BossAcceptanceInstrumentedTest` 12/12 通过；新增真实 Room 库跨 3 个 `BudgetGate` 实例同池余额 100 micros 并发各预留 80 micros 测试：**仅 1 个请求获准进入执行块，其余全部被预算异常拦截**，账本仅 1 条预留记录。


## 4. 覆盖安装升级数据保留

- 覆盖安装升级数据保留（`adb install -r`，绝不卸载）：隔离包先在原安装上写入会话标记并断言成功（step1 `OK (1 test)`），随后 `adb install -r` 覆盖安装新构建隔离 APK（输出 `Success`，无卸载步骤），重装后同一会话 ID 与消息原文逐字仍在（step2 `OK (1 test)`）；三段原始输出日志已保存（该测试在 8.6.1 隔离构建上实测通过；8.6.2 同样只覆盖安装隔离包，不触碰正式包）。

## 5. 真实 1 GiB 级低压缩率附件流式备份与恢复（8.6.1 轮实测；`DalyokoBackupEngine` 在 8.6.2 未改动）

- **合成源字节数**：1,163,919,360 字节（1110 MiB，3 个固定种子高随机二进制文件；测试前 `/data` 可用 9,076,514,816 字节 ≥ 7 GiB 门槛，测试操作后清理前可用 5,587,787,776 字节）。
- **备份 ZIP 字节数与压缩率**：1,164,278,330 字节，压缩比（ZIP 字节 / 源字节）= **1.000308**（接近 1.0，证明是高随机不可压缩字节真实流式打包，而非高重复文本压缩假象）。
- **各阶段耗时（模拟器实测）**：源文件流式生成与入库 **8,775 ms**；`.dalyoko` 流式导出 **76,356 ms**；逐块 SHA-256 校验 `verifyBackup` **17,737 ms**；`INDEPENDENT_COPY` 独立副本恢复（含附件字节回写与 Room 插入）**47,557 ms**。
- **字节一致性**：恢复后全部附件流式 SHA-256 与源文件逐一相等（`allRestoredSha256Match = true`）。
- **内存占用**：进程 `/proc/self/status` VmHWM 测试前 298,540 KB、测试后 298,540 KB（进程历史峰值约 291.5 MiB，测试期间未突破既有峰值；流式 64 KB 缓冲未把 1.1 GiB 字节读入 Java 堆）；`finally` 清理后磁盘空间恢复。

低存储、篡改与中断保护测试在 8.6.2 上回归通过：配额不足覆盖导出时旧备份 SHA-256 完全不变且无 `.partial` 残留；篡改迁移包工作区字节或伪造数据库版本号会在写入前拒绝；预置 `RUNNING` 任务在重启恢复时转为中断不自动重跑；完整迁移恢复后接真实 `ChatQueueDrainer` 观察 2.5 秒模型调用数为 0。

## 6. 用户操作性能与启动实测（8.6.1 轮实测；ChatScreen 路径/启动结构在 8.6.2 未改动）

| 指标 | 评审参考目标 | 本轮实测值（模拟器离线） | 是否达到参考目标 |
| --- | --- | --- | --- |
| 冷启动到首屏（`am force-stop` 后 `am start -W` TotalTime） | ≤ 2,000 ms | 3 次 `COLD` 样本 [7954, 8146, 7200] ms，均值 **7766.67 ms** | **未达标**（x86_64 2 GB 模拟器含进程冷启动与容器初始化开销，如实列出） |
| 温启动（退到后台返回后重新 `am start` 新建 Activity，`LaunchState: WARM`） | ≤ 500 ms | 5 次 `WARM` 样本 [5960, 6140, 6985, 5077, 4823] ms，均值 **5797.0 ms**；仅把已有任务拉回前台的样本系统不报有效 TotalTime（其 `WaitTime` 样本 [2] ms 另存 JSON） | **未达标**（同上环境限制，不虚报） |
| 百万字级消息树路径重建（内存 2500 条消息 / 1,391,390 字符，首次冷 `reconstructPath`） | 交互流畅 | 首次冷重建 **1.6854 ms**（仅内存树算法，不含 Room 磁盘读取） | 内存算法层毫秒级（不代表整页首屏总耗时） |
| 叶分支交替切换（在 `bm2499` / `bm1200` 两叶间交替做 100 次内存 `reconstructPath`） | 交互无明显卡顿 | 100 次平均 **0.9937 ms/次** | 内存算法层毫秒级 |
| 5,000 条消息本地搜索（Room DAO 关键词查询，跑 5 次） | 快速返回 | 最小 1 ms / 中位 **3 ms** / 最大 4 ms | 本机模拟器 Room 查询毫秒级 |
| 上述连续 100 次叶切换前后的内存变化 | 无明显持续内存增长 | Java 堆 5.71→5.68 MiB；进程 PSS 206,961→199,427 KB（差值 **-7,534 KB**） | 短时 100 次观测未见增长（不能替代长期真机泄漏测试） |

说明：测试环境为 Pixel 7 AVD（API 36，x86_64，约 2 GB RAM）。冷/温启动耗时明显高于评审给出的手机参考目标（≤2,000 ms / ≤500 ms），如实列为未达标；内存路径重建与本地搜索耗时仅为内存算法或模拟器本地 Room 查询口径，不外推为真机整页首屏指标。

## 7. 离线长对话基准结果（非真实模型跑分）

### 7.1 7 状态 × 400 题多状态评测

| 评测状态 | 400 题准确率 | 较 RAW 降幅（百分点） | 来源定位准确率 | 分支隔离错题数* | 固定约束保留率 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 原始对话（`RAW`） | 1.0000（400/400） | 0.00 | 1.0000 | 0 | 1.0000 |
| 第一次压缩后（`COMPACT_1`） | 0.7175（287/400） | 28.25 | 1.0000 | 20 | 1.0000 |
| 第五次压缩后（`COMPACT_5`） | 0.6300（252/400） | 37.00 | 1.0000 | 27 | 1.0000 |
| 第十次压缩后（`COMPACT_10`） | 0.5375（215/400） | 46.25 | 1.0000 | 32 | 1.0000 |
| 切换模型后（`MODEL_SWITCH`） | 1.0000（400/400） | 0.00 | 1.0000 | 0 | 1.0000 |
| 切换分支后（`BRANCH_SWITCH`） | 1.0000（400/400） | 0.00 | 1.0000 | 0 | 1.0000 |
| 备份恢复后（`BACKUP_RESTORE`） | 1.0000（400/400） | 0.00 | 1.0000 | 0 | 1.0000 |

\* `crossBranchContaminationCount` 字段口径为 `BRANCH_ISOLATION` 未答对题数（含未命中，不等同于全部为平行分支值混入）。

### 7.2 8 维 600 题 × 4 档规模 × 5 策略对照实验（2 个种子 [101, 202] 均值，共 40 次运行）

| 目标字符规模 | 上下文策略 | 事实召回 | 事实准确率 | 修订正确率 | 分支泄露率 | 引用准确率 | 固定约束保留率 |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 10,000（1 万） | 仅保留最近消息（`RECENT_ONLY`） | 0.2000 | 0.2000 | 0.2200 | 0.0000 | 0.2000 | 0.0000 |
| 10,000（1 万） | 单次全局摘要＋尾部原文（`GLOBAL_SUMMARY`） | 0.9367 | 0.8683 | 0.9400 | 0.4100 | 0.9400 | 0.0000 |
| 10,000（1 万） | 分段摘要合并＋尾部原文（`SEGMENT_SUMMARY`） | 0.8983 | 0.8483 | 0.9200 | 0.3000 | 0.9000 | 0.0000 |
| 10,000（1 万） | 分段摘要＋固定事实块（`SEGMENT_PLUS_PINS`） | 0.8983 | 0.8483 | 0.9200 | 0.3000 | 0.9000 | 1.0000 |
| 10,000（1 万） | DALYOKO 完整上下文策略（`FULL_CONTEXT_POLICY`） | 1.0000 | 1.0000 | 1.0000 | 0.0000 | 1.0000 | 1.0000 |
| 1,100,000（110 万） | 仅保留最近消息（`RECENT_ONLY`） | 0.0033 | 0.0033 | 0.0000 | 0.0000 | 0.0000 | 0.0000 |
| 1,100,000（110 万） | 单次全局摘要＋尾部原文（`GLOBAL_SUMMARY`） | 0.9183 | 0.8500 | 0.9200 | 0.4100 | 0.9200 | 0.0000 |
| 1,100,000（110 万） | 分段摘要合并＋尾部原文（`SEGMENT_SUMMARY`） | 1.0000 | 0.9767 | 1.0000 | 0.1400 | 1.0000 | 0.0000 |
| 1,100,000（110 万） | 分段摘要＋固定事实块（`SEGMENT_PLUS_PINS`） | 1.0000 | 0.9767 | 1.0000 | 0.1400 | 1.0000 | 1.0000 |
| 1,100,000（110 万） | DALYOKO 完整上下文策略（`FULL_CONTEXT_POLICY`） | 1.0000 | 1.0000 | 1.0000 | 0.0000 | 1.0000 | 1.0000 |

全部 40 次运行的真实 JSON 序列化回环前后准确率差值均为 `0`，真实人民币费用均为 `N/A (离线无付费调用)`。**重要局限**：读者是规则检索器而非大语言模型，摘要为规则抽取而非神经摘要；结果只反映上下文组装管线的结构行为，不代表任何真实付费模型在真实自然语言对话中的记忆分数。

## 8. 尚未验证项（诚实边界）

- 未做真实付费模型 API 矩阵验证（需用户自行填入自己的 Key 并明确授权后验证）。
- 未做 ARM64 多台低内存真机 / 国产 ROM / 平板矩阵、Wi-Fi 切移动网络运营商切换、锁屏 10 分钟后台保活、系统 OTA 升级与数小时连续内存曲线测试。
- 试做与文件快照单文件保护上限为 4 MiB，超出上限的文件明确跳过/拒绝无保护采用（设计取舍，非缺陷隐瞒）。
- GitHub Actions 未在云端运行（PAT 缺 `workflow` scope，工作流模板保存在 `ci/android-ci.yml`）；以上结果均来自本地真实构建与测试。

---

## 附：8.6.2 阶段 B 全库遍历修复历史摘要（Wave 1 / Wave 2，已包含在当前代码提交中）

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

## 附：外部第三轮可靠性审查 N20–N35 与 R1 修复记录（历史已合入提交摘要）

- 第三轮外部静态审查针对提交 `5b4627d` 提出 N20–N35 共 16 项与候选点 R1–R4；本人选定全部 16 项正式问题与 R1 修复，三波均已通过字节一致 REST 推送到 GitHub `main` 并包含在当前代码树中：
  - 第三轮 Wave A（外部第三轮可靠性审查 Wave A：N20、N32、N33、N34、N35、N23、N24、N27、N26）：`850bbbd2e285b15c77d66b77e38a1f06701378e2`；
  - 第三轮 Wave B：`95ec7ddc41bac33acebc42c16462d6a4e7feb650`；第三轮 Wave C：`7c25afa1707d1c954250e94b95c62b88be9381a7`。
- 第三轮 TDD 实测摘要（详细 RED/GREEN 原始日志目录与计数保存在本地验收证据 JSON）：Wave B 新增 RED 类在未改生产代码上 7/7 业务断言失败（`phaseB-wB-red4`），修复后同轮 16 设备类 88 项 + 8 JVM 类 30 项首轮全过；Wave C 新增 RED 类 4/4 业务断言失败（`phaseB-wC-red4`），修复后 18 设备类 97 项 + 3 JVM 类 12 项通过。
- 第三轮第一轮全量（`7c25afa`）曾捕获旧预算恢复夹具（`PRICED` 但价格快照为 null）与 N32 拒绝零结算契约冲突，保留 N32 生产防护仅修夹具默认快照后重跑；该闭环已在后续提交纳入回归。
- 第三轮候选点 R2–R4 未改边界保持原有说明：R2 审批超时暂停为既定安全策略；R3 队列查询已有确定性排序兜底；R4 已有哈希快照与中断不自动重发缓解，新增状态表不符合 Room v11 约束。


---

## 附：外部第四轮可靠性审查 N36–N57 全 22 项修复与验证记录（TDD 先红后绿）

- **审查来源与范围**：外部审查者在提交 `d7054ec`（未含紧随其后的纯文档提交）基础上提出 N36–N57 共 22 项。本人明确选定 **全部 22 项 N36–N57 修复**，并选定修完后重新干净全量验收、冻结新 `FINAL_SHA` 与刷新桌面原签名 APK 和 PDF/DOCX/MD。
- **四波修复提交（均已字节一致 REST 推送并核验为干净验证代码提交 `37638ad574ee51a7cfc8b14951cefee7aba5a7e1` 的祖先）**：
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
  - GREEN（目录 `phaseB-wF-green3`，`--expect-pass`）：设备侧 **16 个测试类全过、共 91 项通过**；JVM **3 个类 12 项通过**。补充说明：phaseB-wF-green 因新增 ChatViewModel 字符串里 Regex("\s+") 被 Python 转义成单反斜杠导致主源码编译失败（未跑测试），修复该字符串转义为双反斜杠后重跑；；phaseB-wF-green2 跑完 16 设备类其中 15 类全过（N46/N47/N48 及 N55 seam 均已通过），唯一 n54 在核心「预算池总数不变」断言已通过的情况下挂在自加的额外断言（夹具预置池 maxRequests=5 而 N29 按设计将池上限刷新为设置默认 40，报 expected:<5> but was:<40>）；仅将该测试断言改为等于当前设置 taskMaxRequests，生产代码未再改动；；phaseB-wF-green3 后台完整重跑全部 16 设备类 + 3 JVM 类，外层严格断言退出码 0 且全部 ok 通过（16 设备类 91 项 + 3 JVM 类 12 项全过）。
- **Wave G（插话取出未确认窗口保护、插话首写即 PAUSED、工作区迁移取消与断电恢复、文档正式称呼）**（提交 `b00d431c54c4a924b338e0a23e3adb4a9aca9fd7`，覆盖 N39、N52、N53、N57）：
  - RED（生产源码未改动，目录 `phaseB-wG-red`）：新测试 **3/3 项业务断言失败**（0 崩溃）。phaseB-wG-red 在未修改生产代码（44088d5）上一次编译通过并拿到 3/3 业务断言失败、0 崩溃：N52 插话在 emit 后、ack 前崩溃重启未重新送达（SteerInbox 无 ack 记账）；N53 未送达插话先落 QUEUED 后单独 markPaused（两次写库非原子，暂停失败即留 QUEUED 被排空）；N39 restoreFullMigrationToDefaultWorkspace 抛 CancellationException 未恢复旧默认工作区。
  - 辅助/钩子测试轨说明：N39 断电恢复/提交后取消边界与 SteerInbox ack 多重集记账单测在 V87WaveGSeamGuardsTest（GREEN-only seam 轨，3 项），与生产恢复函数及 SteerInbox 同一实现。
  - GREEN（目录 `phaseB-r4-wG-bare-fix`，`--expect-pass`）：设备侧 **10 个测试类全过、共 55 项通过**；JVM **1 个类 5 项通过**。补充说明：Wave G 初始 GREEN：phaseB-wG-green 生产编译通过但 seam 测试漏 import MessageRoles 未执行测试；补测试 import 后 phaseB-wG-green2 以 --expect-pass 跑 15 设备类 80 项 + 1 JVM 类 5 项一次全过。；第四轮全量首轮（b00d431c，91/92 类首轮过）捕获 N39 在裸目标 filesDir 未创建时写标记 ENOENT，修复后定向回归 phaseB-r4-wG-bare-fix 以 --expect-pass 跑 10 设备类 55 项（含 V87WaveCGreenGuardsTest 4/4 与新增裸目录恢复/取消测试）+ 1 JVM 类 5 项全部一次通过；此处 greenEvidence 记录该最新定向回归，最终全量结果以干净全量第二轮 summary.json 为准。
- **第四轮干净全量首轮捕获的真实边界缺陷与闭环重跑（如实记录，不隐瞒首轮）**：第一轮对代码提交 `b00d431c54c4a924b338e0a23e3adb4a9aca9fd7` 的干净树 `--no-build-cache` 构建通过（JVM 310 项 0 失败、Lint 0 Error），全量隔离仪器枚举 92 类，首轮 **91/92** 类一次通过（首轮方法通过 428/429）；唯一未一次通过的 `com.example.dalyoko.data.backup.V87WaveCGreenGuardsTest` 的 `externalResultFieldsAndPartialPreferenceFailureKeepActivatedWorkspaceAndAttachments` 在独立 `pm clear` 复跑仍失败（首轮与复跑原始日志均在 `full-instrumented-r4-final/`）。根因：`Wave G N39 writePendingMarker 在目标 filesDir 尚未在磁盘创建时写 .tmp 标记抛 FileNotFoundException ENOENT（真实生产边界缺陷）；Wave G 定向测试预先写 old.txt 创建了父目录漏测裸目录路径。`。修复方式：restoreFullMigrationToDefaultWorkspace 在 nonEmpty 空库校验后创建 canonFilesDir，writePendingMarker 兜底父目录 mkdirs，并新增裸目标目录恢复与取消 seam 回归测试。 修复提交为 `342f81cc5bad964dd98024b157f1512f5bc0e2d5`（祖先关系已脚本核验）。定向回归全过后，在该修复包含在内的最终代码提交 `37638ad574ee51a7cfc8b14951cefee7aba5a7e1` 上重新从头完整执行干净 `git archive` 无缓存构建与全新目录全量隔离仪器测试（即上方第五节与下方明细表数字）；本节不沿用第一轮 `91/92` 的部分通过结果冒充全量通过。
- **最终代码提交的干净树与全量隔离复验**：对代码提交 `37638ad574ee51a7cfc8b14951cefee7aba5a7e1` 执行干净 `git archive` 无缓存构建与全新目录全量隔离仪器复验。首轮一次通过 **106/107** 个测试类（首轮方法计数执行 479 项、通过 478 项）；首轮未一次通过类 ['com.example.dalyoko.harness.AgentApprovalUiInstrumentedTest'] 经独立 `pm clear` 复跑通过 1/1 类，最终覆盖 **107/107** 类、通过类内 OK 计数 **479** 项（复跑与首轮分开记录，不写成首轮全过）。

**N57 要求的方法级最终验收明细表（本表数字由脚本直接读取干净 XML 与 `summary.json` 生成）**：

| 项目 | 实测记录 |
| --- | --- |
| 评阅冻结文档提交 | 本表所在提交即纯文档冻结提交（提交推送后实时核验本地 `HEAD` == GitHub 远端 `main` == 课程报告封面 40 位 SHA，其 `app/` 树与下一行代码提交逐字节一致） |
| 干净验证代码提交 | `37638ad574ee51a7cfc8b14951cefee7aba5a7e1`（完整 40 位 SHA；最终冻结提交 `app/` 树与其完全相同） |
| App 源码树 Git tree SHA | `eaa0c198911fae4e8683a611f40545698acaca59` |
| 干净目录构建方式 | `git archive` 导出独立短路径目录 + `--no-build-cache` 离线构建，验证后临时目录已清理 |
| Debug 构建 | assembleDebug 成功 = **True** |
| Release 构建 | assembleRelease 成功 = **True**（干净树仅验证编译，未安装正式包） |
| JVM 单元测试（方法级） | XML 声明总数 **356**，失败 **0**、错误 **0**、跳过 **2**（非跳过通过数 **354** / 非跳过执行数 **354**）；测试套件 XML 文件 72 个 |
| 隔离仪器测试（方法与类双口径） | 枚举测试类 **107** 个、源码 `@Test` 注解声明 **479** 项（归属遗漏 0）；最终通过类覆盖测试方法数 **479**，最终通过类内 OK 计数 **479**；首轮方法执行 **479** / 首轮通过 **478** |
| Lint | Error **0**、Warning **34**、Hint 3、Baseline 未启用单独 baseline 文件（按源码 lint 直接统计） |
| Android 测试环境 | Pixel_7_API_36 模拟器（x86_64，Android API 36，2 GB RAM，4 vCPU），软件渲染 `-gpu swiftshader_indirect -noaudio`；每类前隔离包 `pm clear` + 独立 `am instrument` 进程 |
| 安装/隔离方式 | 干净隔离构建 `-PisolatedTest=true` 安装到 `com.example.dalyoko.validation`；另有真实 `adb install -r` 覆盖安装数据保留验证；正式包 `com.example.dalyoko` 从不安装/清数据 |
| 明确不覆盖事项 | 真实付费模型 API 与云端文件存储、ARM64 真机硬件差异矩阵、真实跨两台物理手机换机（采用双隔离模拟环境测试 + 内置演练按钮） |

**全量首轮与复跑说明**：首轮一次通过 **106/107** 个测试类（首轮方法计数执行 479 项、通过 478 项）；首轮未一次通过类 ['com.example.dalyoko.harness.AgentApprovalUiInstrumentedTest'] 经独立 `pm clear` 复跑通过 1/1 类，最终覆盖 **107/107** 类、通过类内 OK 计数 **479** 项（复跑与首轮分开记录，不写成首轮全过）。

---

## 附：外部第五轮可靠性审查 N58–N70 全 13 项与额外一致性项修复记录（Wave H / I / J / K，TDD 先红后绿）

- **审查来源与选定范围**：外部审查者以代码提交 `342f81cc`（其 `app/` 树与第四轮纯文档冻结 `111cb426` 逐字节一致）为基准静态审查并提出 N58–N70 共 13 项、持久任务权限模式双读额外项与 T01–T30 测试清单。本人选定 **全部 13 项 + 权限模式一致性 + N65 无效断言测试修复**，并拍板修完后重新干净全量验收、冻结新 `FINAL_SHA` 与刷新桌面原签名 APK 和课程 PDF/DOCX/MD（新 `FINAL_SHA` 取代 `111cb426`）。
- **四批修复提交（均已字节一致 REST 推送并核验为干净验证代码提交 `37638ad574ee51a7cfc8b14951cefee7aba5a7e1` 的祖先）**：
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
  - GREEN 说明：首轮 GREEN（r5-wI-green）与第二轮（r5-wI-green2）均仅因新增 GREEN-only seam 测试源编译错误未执行任何测试（首写 permissionMode.value 赋值与 DAO getByConversation 猜测名、随后 settingsStore.permissionMode 实为 Flow 误用 .value），生产代码自首次 GREEN 编译起未再改动；；phaseB-r5-wI-green3 以 --expect-pass 完整运行 9 个设备类（50 项：新 9 项 RED 全转绿 + 3 项 seam + Wave E seam/queue/UI 既有回归 + HarnessAndQueueBugfix、V87WaveBGreenGuards、V85ReliabilityAndBackup、V87WaveAExistingApiRed）首轮实际执行即一次全过，外层严格断言退出码 0 且 9/9 类 ok。
- **Wave J（N64 / N65 / N69 与冻结上下文、权限单次捕获）**（提交 `d09622135fde9a565a46a6ee0e52940ab3b78741`，覆盖 N64、N65、N69）：
  - 设备侧 RED（生产源码未改动，目录 `phaseB-r5-wJ-red2`）：**4/5 项断言失败**（崩溃标记见 notes）。
  - RED 说明：phaseB-r5-wJ-red2 在未改生产代码（5b7ca043）上一次编译执行：V87WaveFSeamGuardsTest 重写为非空精确断言后 1/1 失败，输出 expected:<[A.pdf, C.pdf]> but was:<[]>（直接证明空集选择退化时测试必失败、消除 vacuous pass，同时暴露快照清单漏掉检查点 A/C 的生产缺陷）；V87WaveJFrozenContextRedTest 中 N64（请求含后续 ONLY_B_731）、N65 CTX-01/02（expected [A,C] was [A,B,C] 混入 B 及历史窗口漏选）、N69（等长 FIRST→OTHER 仍复用旧远程 ID 只上传 1 次，expected 2 was 1）共 3 项业务断言失败，0 崩溃；合计 4/5 失败。；同轮第 5 项 CTX-04（快照后 C 文件被删时 executeScheduledTask 须返回 RESULT_UNKNOWN 且不启动运行）在基线代码上已被前置守卫返回 RESULT_UNKNOWN 而通过——未改测试去强行凑红，保留作回归守卫并在此如实说明。；首轮 r5-wJ-red 仅因测试源 N69 finally 块里把 container 误写为 c 导致编译失败（未运行测试、生产未改），修正该变量名后 r5-wJ-red2 得到上述干净 RED。
  - 辅助/seam 测试轨说明：T19 复制附件期间切换权限模式（冻结确认时权限、快照 PAUSED 与任务权限一致）、T20 任务等待期切换激活服务商（前置暂停 RESULT_UNKNOWN 且不启动 agent_runs）、CTX-03 检查点空附件选择无额外附件共 3 项在 GREEN-only 的 V87WaveJSeamGuardsTest 执行（T19 使用生产复制后钩子，与生产同一环境判断分支）。（后续说明：Wave K 定向全量回归发现该 T20 初版暂停语义过宽——任务本就应绑定非激活服务商执行；已在 Wave K 移除激活服务商相等性拦截并更新 T20 seam 验证不劫持路由，详见 review-r5-waveK.json 与 Wave K 全量记录。）
  - 设备侧 GREEN（`--expect-pass`）：**10 个设备类全过、共 37 项通过**（目录 `phaseB-r5-wJ-green2`）。
  - JVM 侧 GREEN（`--expect-pass`）：**2 个 JVM 类 43 项通过**。
  - GREEN 说明：首轮 GREEN（r5-wJ-green）10 个设备类中 9 类全部通过（含重写后的 N65 非空精确测试 V87WaveFSeamGuardsTest、N64、N69、CTX-04、T19、T20、V86LongContext、V6Acceptance、StrictAttachmentBudget、V87WaveFPersistTask 等回归），唯一 n65 测试第 183 行自加的 file 块计数按消息条数而非块数统计（两个 file 块位于同一条消息 contentBlocks，uploaded1 前一行已断言恰为 A/C 2 个文件）报 expected 2 was 1；；仅将该测试计数改为统计 file_id 块出现次数后，对最终代码完整重跑 r5-wJ-green2 全部 10 个设备类（37 项）+ 2 个 JVM 类（43 项）以 --expect-pass 一次全过，外层严格断言退出码 0 与类数精确匹配。
- **Wave K（N66 / N67 / N68 / N70 模型协议与文件回滚）**（提交 `565dd104ced8b7b62643269166ac6ac8f66046f2`，覆盖 N66、N67、N68、N70）：
  - 设备侧 RED（生产源码未改动，目录 `phaseB-r5-wK-red`）：**2/2 项断言失败**（崩溃标记见 notes）。
  - JVM 侧 RED（未改生产代码）：**9/9 项失败/错误**。
  - RED 说明：phaseB-r5-wK-red 首轮即在未改生产代码（d0962213）上跑出 JVM 9/9 失败（0 error）+ 设备 2/2 业务断言失败（0 崩溃）：N66 截断 JSON/数组/null 参数均被旧适配器替换成 {} 执行（工具执行计数 expected 0 was 1），path 传数字 123 违反 string 类型声明也直接执行；N67 仅 [DONE]、仅 usage、纯空白、仅 reasoning 四种响应全被旧 AgentEngine 记为 COMPLETED；N68 缺 index 两个不同 ID 调用合并为 1 个导致参数拼接（expected 2 was 1）；N70 同毫秒 UUID 字典序与系统时钟回拨把 A→B→C 排序颠倒导致正常回滚产生 1 次虚假 conflict（conflicts expected 0 was 1）。
  - 辅助/seam 测试轨说明：合法 {} 与合法 path 正常执行 + 错误反馈模型闭环、缺 index 单调用无 id 续片兼容、index 交错多调用分离、allowEmptyFinalResponse 显式允许空与 MODEL_ERROR 区分（JVM seam 4 项），T30 100 文件 1000 操作全量查询次数计数与耗时输出（设备 seam 1 项），以及 T19/T20/CTX-03（复用 Wave J 类并更新 T20 为最终 admit 语义）在 GREEN 测试轨执行。
  - 设备侧 GREEN（`--expect-pass`）：**14 个设备类全过、共 95 项通过**（目录 `phaseB-r5-wK-green2 + phaseB-r5-wK-t20-final-green`）。
  - JVM 侧 GREEN（`--expect-pass`）：**8 个 JVM 类 82 项通过**。
  - GREEN 说明：如实记录多轮中间过程（不冒充首轮一次全绿）：① phaseB-r5-wK-green 的 JVM 编译因新增 V87ProviderProtocolSeamJvmTest 把扩展函数 toHttpUrl 写成 Companion.toHttpUrl(it) 编译失败（0 测试执行，生产 main 已编译通过），设备侧 13 类中 12 过 1 败——失败 HarnessAndQueueBugfix.scheduledTaskFailureBeforeCommitNeverReusesOldCompletedRun 15s 超时，实证查出 Wave J 初版自加的 T20 守卫把非快照任务外部 upsert 卡在 PENDING_CONFIRM；；② 移除该自定义状态改写块后完整重跑 phaseB-r5-wK-green2：JVM 8 个类 82 项全部一次通过；设备侧 13/14 类通过（含 HarnessAndQueueBugfix 9/9 已修复转绿、N70 RED 2/2 转绿、T30 1/1 通过并输出 fullRunOpsQueries=1 与耗时指标），唯一未过的 V87WaveJSeamGuardsTest 是新 T20 测试夹具给强制 HTTPS 校验的自定义服务商传了 http://127.0.0.1 在 upsertProviderProfile 阶段被抛 IllegalArgumentException（未进入被测代码）；；③ 仅改测试夹具 baseUrl 为 https://127.0.0.1:${port} 后跑 r5-wK-jseam-green3，该 T20 测试进入 executeScheduledTask 发现既有 SendSnapshotManager.validate 本就带 checkActiveProfile=true（活动服务商切换时 admit 返回「活动服务商已切换…请重新确认服务商后发送」→ executeScheduledTask 返回 RESULT_UNKNOWN），而我们测试误断言期望离线 COMPLETED；；④ 将 T20 seam 断言对齐既有 admit 真实语义（快照任务切换激活服务商返回 RESULT_UNKNOWN 待重新确认、0 agent_runs、新端点 0 TCP 连接、任务保持 PENDING_CONFIRM）后，在 src/main 与 green2 构建完全未变的前提下，用 r5-wK-t20-final-green 同轮重跑 V87WaveJSeamGuardsTest（3/3 过）与 HarnessAndQueueBugfixInstrumentedTest（9/9 过）全绿；本 greenEvidence.device 为 green2 其余 12 个非重叠设备类 + t20-final-green 这 2 个设备类的并集（14 类全 ok），jvm 为 green2 的 8 类全 ok，生产 src/main 自 green2 构建后零改动。；T30 实测指标（来自 phaseB-r5-wK-green2 原始 am instrument 日志）：{"fullRunOpsQueries": 1, "newFullRollbackMs": 862.819, "oldPatternInMemSortLoopMs": 206.057, "files": 100}；同算法宿主机 JDK 纯排序/分组对照见 logs/t30-jvm-sort-bench.json（旧 100 次全量排序 14.711 ms vs 新一次排序+分组 0.360 ms，纯 CPU 口径不含磁盘/DB）。

**T01–T30 测试清单覆盖对照表**：

| 清单分组 | 覆盖实现与实测结果 |
| --- | --- |
| T01–T06（N58/N59 迁移故障注入） | 已覆盖：提交后标记 IOException 文件完整、移动后/标记前断电启动恢复、renameTo=false 保标记重试、DB 不可读 UNKNOWN 保留现场、损坏 JSON 标记保留、二次启动幂等 |
| T07–T14（N60–N63 草稿与队列） | 已覆盖：纯文本提交后取消不重复、缺 1/全部附件与损坏 JSON 拦截保留草稿、重试复制防缓存清理、并发 20 次重试与跨 VM 重试仅 1 快照、删草稿失败整事务回滚、恢复期间输入新内容与退出取消不丢原稿 |
| T15–T20、T27（N64/N65/N69/权限） | 已覆盖：空会话任务请求不含 ONLY_B_731 与后续附件、检查点 A/C 在可见/非可见历史均入请求且 B 不入、C 缺失拦截执行、复制期切换权限冻结 PAUSED、等待期切换激活服务商时快照任务经既有 admit 暂停返回 RESULT_UNKNOWN 待重新确认（0 模型运行、新端点 0 TCP 连接、任务保持待确认），非快照任务按绑定服务商路由、等长改内容重传新远程 ID |
| T21–T26（N66–N68 模型协议） | 已覆盖：Anthropic 参数截断/数组/null/path 数字类型拒绝执行并回错误反馈、合法 {} 与合法 path 正常执行；DeepSeek 仅 [DONE]/仅 usage/纯空白/仅 reasoning 判 EMPTY_RESPONSE 且费用账本保留队列暂停；缺 index 不同 ID 不混合、单调用无 id/index 续片兼容、index 交错多调用分离 |
| T28–T30（N70 回滚顺序与效率） | 已覆盖：同毫秒 UUID 逆序与系统时钟回拨按 rowid 因果序正确回滚；100 文件 1000 操作全量操作读取次数 == 1（由逐文件 O(F·R log R) 重排降为一次 O(R) 读取加按路径局部读取） |

**N65 变异/空集测试可信度证明（回应外部审查「如何保证测试能发现错误」）**：重写后的 `V87WaveFSeamGuardsTest` 在未改生产代码上实测失败输出为 `expected:<[A.pdf, C.pdf]> but was:<[]>`——即当附件选择实际退化为空集合时断言精确失败，空集相等的 vacuous pass 在数学上不再可能成立。
**N70 复杂度与实测指标**：原回滚在循环前 1 次加逐文件锁内各 1 次调用全量 `allRunOps(runId)` 并按 `(createdAt, id)` 在 Kotlin 侧 `sortedWith`，共 F+1 次全量拉取与排序，排序复杂度 $O(F \cdot R \log R)$、物化实体行数 $(F+1)R$；修复后全量 `allRunOps` 每轮回滚仅读取一次（计数器 `fullRunOpsFetchCountForTest == 1`），去掉 Kotlin `sortedWith` 改由 SQL `ORDER BY rowid ASC`（隐式 rowid 单调递增与写入因果序一致，不占实体列、不改 Room schema），逐文件在锁内改调 `getAllForPath` 只返回该路径 $r_i$ 行做局部过滤 $O(r_i)$（物化行数 $R+\sum r_i \le 2R$、0 次 Kotlin 全表排序）。精确上界：局部过滤合计 $O(R)$；前置 `anyCommittedEvidence` 预扫（典型短路 $O(R)$）与仅有 `runId` 单列索引下逐文件 SQL 按路径过滤的索引行访问最坏均为 $O(F \cdot R)$，故整体最坏 $O(F \cdot R)$，消去了 $\log R$ 排序因子，并消除随机 UUID 字典序乱序与时间戳回拨误判。 实测指标：{"fullRunOpsQueries": 1, "newFullRollbackMs": 862.819, "oldPatternInMemSortLoopMs": 206.057, "files": 100}。

- **最终代码干净全量结果（脚本读取当前干净验证 summary.json）**：本轮 107 类全量首轮一次通过 **106/107** 类（首轮方法通过 478/479），首轮未一次通过类经独立复跑通过 1/1 类，最终覆盖 107/107 类（首轮与复跑分开记录）。

---

## 附：Antigravity 静态审查 BUG 边界修复与安全扩展记录（W1 / W2 / W3 / W4，TDD 先红后绿）

- **审查来源与拍板边界**：Antigravity 对第五轮修复后冻结版本 `37f4bbc1`（下载 `main.zip` 源码包）进行逐行静态审查，提出 BUG-1～21、ARCH-1、INAPP-1～5 及后续补充的第 6～8 节设计建议。本人拍板 **按既定硬边界修复可安全落地的代码问题并重新干净全量、冻结新 `FINAL_SHA`（取代第五轮 `37f4bbc1`）、刷新桌面原签名 APK 与课程 PDF/DOCX/MD（尚未上传 Canvas）**，并要求动态跟踪审查文档更新。本次纳入 BUG-1～11 与 BUG-13～21 共 **20 项代码 BUG**（脚本断言 `fixedItems` 中 `AG-BUG-*` 恰好等于该 20 项无重无漏），加上 Section 6 中安全的 Hook 管线、可选输出落盘与死循环检测、INAPP-2 的 CI 文案校准与 INAPP-1 的课程报告 AI 声明去聊天原话整改（在本地报告生成环节落实）。唯一跳过的代码项为 BUG-12（改 `exportSchema`/`AppDatabase`）。
- **四批修复提交（均已字节一致 REST 推送并核验为干净验证代码提交 `37638ad574ee51a7cfc8b14951cefee7aba5a7e1` 的祖先）**：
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
- **本轮干净构建首轮 Lint 拦截与闭环（如实记录，未进入仪器阶段）**：第一轮对代码提交 `c59bcc453150a380ccdaaa29637deb34daae8f04` 执行干净 `git archive --no-build-cache` 构建时 `:app:testDebugUnitTest` 通过，但 `:app:lintDebug` 检出 `FileSearchTools.kt` 中 `ArrayList.removeLast()` 绑定 Java 21 `SequencedCollection.removeLast()` 需 API 35（项目 minSdk 26）而报 `NewApi` Error，构建在 Lint 阶段中止、未进入隔离仪器全量阶段（原始日志见 `clean-archive-862b-build.log` 与本地记录 `review6-full-run-round1.json`）。修复为改用 API 1 即有的 `removeAt(stack.size - 1)`（本地增量 Lint 0 Error 已预验证），闭环提交为 `37638ad574ee51a7cfc8b14951cefee7aba5a7e1`；本表与第五节全部数字均取自最终代码提交 `37638ad574ee51a7cfc8b14951cefee7aba5a7e1` 上重新从头执行的完整干净构建与全新目录全量隔离测试，未沿用任何首轮部分结果。

- **本轮最终代码干净全量结果**：本轮 107 类全量首轮一次通过 **106/107** 类（首轮方法通过 478/479），首轮未一次通过类经独立 `pm clear` 复跑通过 1/1 类，最终覆盖 107/107 类（首轮与复跑严格分开记录，未写成首轮全过）。
