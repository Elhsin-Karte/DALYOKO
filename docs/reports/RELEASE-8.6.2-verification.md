# DALYOKO V8.6.2 发布验收与实测报告（离线 / 模拟器口径）

- 产品版本：`8.6.2`（`versionCode = 80620`），Room 数据库版本：`11`（未升版、无破坏性迁移）。
- 代码与独立文档提交：`d7054ec116ded9532a1424333be0af8fcef5472c`（`app/` 源码树 Git SHA：`c812140845a0c50fba2bef3be53053ab35ba3f65`）。
- 本文件所有数字均来自磁盘真实测试 XML、`summary.json`、仪器测试原始日志或 `am start -W` 原始输出，未手填、未把评审参考目标当成实测结果。
- 测试边界：全程未调用任何真实付费模型 API，未读取或使用用户 API Key；模型交互验证均使用离线假 `ModelProvider` 或 `127.0.0.1` 回环 HTTP 服务。所有清数据测试只对隔离包 `com.example.dalyoko.validation` 执行，正式包 `com.example.dalyoko` 未被安装、覆盖或 `pm clear`。

## 1. 干净树构建（无构建缓存）

- **干净树构建结果（`git archive` 导出代码提交 `d7054ec116ded9532a1424333be0af8fcef5472c` 到 `D:\tmp` 独立短路径目录，禁用构建缓存）**：`:app:testDebugUnitTest :app:assembleDebug :app:assembleRelease :app:lintDebug` 全部通过（完整覆盖老大要求的 `assembleDebug` + `testDebugUnitTest` + `lintDebug` 三项，另加 `assembleRelease`），Gradle 退出码 **0**，任务执行计数实测 `105 actionable tasks: 105 executed`（非缓存跳过）。Debug APK 生成=True，Release APK 生成=True（**未安装或导出任何正式包作为交付物**）。
- **JVM 单元测试（干净树 XML 统计）**：共 **310** 项，失败 **0**、错误 **0**、跳过 **2**（测试套件 XML 文件 61 个）。
- **Android Lint（干净树）**：**0 Error** / 33 Warning / 3 Hint。
- **验证后清理与证据副本**：`D:\tmp` 临时干净目录已用扩展路径前缀安全删除；干净树 JUnit XML 与 Lint XML 副本已复制保存到本地验收证据目录（`clean-jvm-xml-862/`、`clean-lint-results-debug-862.xml`、`clean-archive-862-build.log`）。

## 2. 全量隔离仪器测试（每类 `pm clear` + 独立进程）

- **覆盖范围**：从 `app/src/androidTest` 自动枚举全部含 `@Test` 的顶层测试类，共 **83 个测试类**，源码 `@Test` 声明注解总数 **396**（脚本按源码字符偏移归属校验未归属注解数 = 0）；最终通过类覆盖的测试方法数 **396**，最终通过类内 `OK` 计数合计 **396**。
- **首轮结果（每类前 `pm clear com.example.dalyoko.validation` 且断言 `Success` + 独立 `am instrument` 进程，模拟器使用软件渲染 `-gpu swiftshader_indirect`）**：首轮一次通过 **82/83** 个测试类；首轮累计执行 396 项，通过 395 项。
- **首轮未一次通过类与独立复跑（如实记录，绝不把复跑通过写成首轮全过）**：首轮有 **1** 个类未一次通过，在全部首轮结束后对每个未通过类再次 `pm clear` 并在全新独立进程中复跑 1 次；复跑通过 **1/1** 个，最终覆盖通过 **83/83** 个测试类。
  - `V81AcceptanceAndSearchIntegrationTest`：首轮 ok=False（通过 9/10，进程崩溃标记=False）→ 复跑 ok=True（通过 10/10）
- **执行环境说明**：模拟器 Pixel_7_API_36（x86_64 API 36，2 GB RAM，4 vCPU，宿主 20 核）固定使用软件渲染 -gpu swiftshader_indirect -noaudio；已关闭动画与后台自动同步并等待负载收敛（开跑前 loadavg=0.22 0.47 0.76 1/3066 10071）；每类前 pm clear 隔离包并独立 am instrument 进程，且运行器带 SystemUI ANR 弹窗自动恢复、负载保护（loadavg1>30 等待）、Popen 文件重定向、超时 taskkill /F /T 与 INSTRUMENTATION_ABORTED 识别。

### 首轮未通过类与复跑明细表

| 测试类 FQCN | 首轮 ok | 首轮通过/执行 | 首轮进程崩溃标记 | 复跑 ok | 复跑通过/执行 |
| --- | --- | --- | --- | --- | --- |
| `com.example.dalyoko.harness.V81AcceptanceAndSearchIntegrationTest` | False | 9/10 | False | True | 10/10 |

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

- 以下为更早阶段 B 的内部遍历修复历史记录（对应当时的分阶段测试规模，不替代第五节当前最终代码提交的干净树与全量仪器统计；上述提交均已核验为当前干净验证代码提交的祖先，全部包含在本轮全量复验内）。
  - Wave 1 提交：`6f04601e4d4647e2e54690bb66f95b9cd444cef9`；Wave 2 提交：`685168d2bbf5a392bd11ccda0b4f9a1fd347a48c`；导入路径契约回归修复提交：`5b4627dc79c12608220115dba92e29a5e7f9fe92`。
- **Wave 1 TDD 摘要**：未改生产代码时新设备类 `V87Wave1DeepAuditInstrumentedTest` 10/10 断言失败，JVM 预算溢出与递归列表截断复现 RED；修复后新类 10/10 通过，Wave 1 定向组合 9 类 46/46 项通过、JVM 预算与价格 6 类 26/26 项通过。
- **Wave 2 TDD 摘要**：未改生产代码时 Compose 新测试类 `V87Wave2UiPolishInstrumentedTest` 11/11 失败（含触控高度实测 40.38dp 低于 48dp 断言）；修复后 11/11 通过，Wave 2 定向组合设备测试与 WCAG 对比度 JVM 测试全部通过。
- **导入回归闭环**：Phase C 全量跑曾发现 Wave 1 导入哈希命名改变干净 UUID 会话目录名导致 `DeepSeekExportImporterTest` 7 项失败，提交 `5b4627d` 改为干净 ID 保持原名、仅净化后名称加哈希，导入定向回归 4 类 31/31 项全过。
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

## 附：老大第三轮深度审查 N20–N35 与 R1 修复记录（Wave A / Wave B / Wave C，TDD 先红后绿）

- **审查对象与范围**：老大对提交 `5b4627d`（应用版本 8.6.2，静态源码审查）提出 16 个正式问题 N20–N35 及 4 个候选点 R1–R4。本人逐项对照本地真实源码核验（16/16 正式项在源码层均成立），并在选择题中明确选定修复范围为 **全部 16 项 + R1 修复**、课程处理为 **重新冻结新 FINAL_SHA 并刷新报告与 APK**。
- **三波提交（均已通过 GitHub REST 字节一致推送并核对为干净验证代码提交 `d7054ec116ded9532a1424333be0af8fcef5472c` 的祖先）**：
  - Wave A（N20、N32、N33、N34、N35、N23、N24、N27、N26）：`850bbbd2e285b15c77d66b77e38a1f06701378e2`
  - Wave B（N25、N28、N29、N30、N31、R1）：`95ec7ddc41bac33acebc42c16462d6a4e7feb650`
  - Wave C（N21、N22）：`7c25afa1707d1c954250e94b95c62b88be9381a7`
- **Room v11 与依赖硬约束（脚本自动断言通过）**：相对老大审查的 `5b4627d`，`app/src/main/java/com/example/dalyoko/data/local/` 全部数据库实体/DAO/数据库定义文件与 `app/build.gradle.kts` **零差异**（未加表、未加列、未加索引、未改 `DALYOKO_DATABASE_VERSION = 11`、未改 schema identityHash，覆盖升级与 v1–v10 → v11 迁移契约不变）；零新增第三方 Gradle 依赖；全程只对隔离包 `com.example.dalyoko.validation` 运行 `pm clear` 与安装测试，绝不触碰正式包 `com.example.dalyoko` 与用户手机。
- **Wave A 修复与实测**：
  - RED（日志目录 ['phaseB-wA-red', 'phaseB-wA-red-valid']）：JVM 侧 Utf8PreviewBoundaryJvmTest.previewAt64KiBDoesNotSplitUtf8CharactersIntoReplacementChars: preview ended with U+FFFD for c1.txt（同测试类另1精确边界用例基线通过）；仪器侧 V87WaveAExistingApiRedTest 在修正 export_path 夹具后的合法输入下 8 项中 7 项业务断言失败、1 项正向基线通过、0 崩溃：N20 两附件同落 a_b_c.txt、N34 报 File name too long（failed=1）、N32 PRICED null 快照结算成功、N26 旧附件混入新正文与取消丢草稿、N27 16 并发仅 2 个不同 position 与触发器故障留 1 孤儿快照。。
  - 辅助测试诚实说明：N23/N24/N33 原本为 BackupRestoreDialog 内不可独立调用的局部函数，抽成 BackupTransferSupport.kt 顶层可测函数后补 3 个单元测试（修复前因函数未抽离编译期不可独立调用，不冒充断言 RED）。
  - GREEN：既有 API 测试类 8/8 通过，转移辅助函数测试 3/3 通过，另有 10 个回归类合计 56 项通过（证据目录 ['phaseB-wA-green-part1', 'phaseB-wA-green-part2', 'phaseB-wA-dlg-green', 'phaseB-wA-c01-rerun', 'phaseB-wA-c01-r2', 'phaseB-wA-c01-r3', 'phaseB-wA-green-jvm-more']）。
  - 波动如实记录：V85ReliabilityAndBackupInstrumentedTest 初跑 C01 出现一次 25s 超时，随后连续 4 次独立运行该类均 10/10 全过（每次约 7.4s），不冒充首轮一次全过。
- **Wave B 修复与实测**：
  - RED（日志目录 `phaseB-wB-red4`，生产源码未改动）：新增 `V87WaveBExecRedTest` **7/7 项全部业务断言失败（0 崩溃）**，覆盖 N25 相同正文/空正文不同附件被旧模糊恢复误吞、N28 SQLite 触发器注入预算池失败留下任务但删附件、N29 重绑池上限不刷新、N30 重绑快照分支变成用户浏览分支、N31 插话接收后点停止丢失、R1 6/6 轮并发重绑把 RUNNING 写回 PENDING_CONFIRM。
  - RED 夹具迭代诚实记录：phaseB-wB-red (test-only compile error: missing 4 imports) and phaseB-wB-red2 (List/Array Elvis Any inference) did not run tests; app/src/main untouched.；phaseB-wB-red3 had 5 genuine assertion RED plus 2 fixture setup issues (R1 conversation.currentLeafId mismatch caused buildPlanForSnapshot IllegalArgumentException; N31 planTurn taskMode=false forced CHAT hiding tools causing 6s timeout); fixed test fixtures only and re-ran on unmodified production source -> phaseB-wB-red4 7/7 assertion RED in 2.92s.
  - GREEN（日志目录 `phaseB-wB-green`，`--expect-pass`）：新增 7 项 RED 测试全部转绿 + 2 项 GREEN-only 守卫（含 N30 分支不一致拒绝启动任何模型运行）全过；同轮 **16 个设备测试类共 88 项**（含队列/快照/预算/持久任务中心/可靠性回归）与 **8 个 JVM 测试类共 30 项**首轮一次全过。
- **Wave C 修复与实测**：
  - RED（日志目录 `phaseB-wC-red4`，生产源码未改动）：`V87WaveCExistingApiRedTest` **4/4 项全部业务断言失败（0 崩溃）**——删除模拟源设备 A 后，旧代码恢复出的聊天/导入附件与快照/草稿/定时任务附件仍指向已不存在的源路径；ZIP 内无任何外部附件二进制条目；N22 按旧 UI 隔离目录恢复后真实默认 `FileListTool()` 输出 `(empty)` 看不到 `probe.txt`。
  - RED/GREEN 测试源差异透明披露：N21 三项测试源在 RED 与 GREEN 间逐字节一致；N22 一项仅把旧 UI 恢复入口（3 行 `restoreFullMigration(..., destWs=workspace-full-migrated-*)`）换成正式新入口（1 行 `restoreFullMigrationToDefaultWorkspace(...)`），其余断言行完全一致。RED 测试文件 SHA-256 `5b5b04f3da4e65952ea0fb59db7770de69fb4f1d5dc6693fb36d8e455843ba11`，GREEN 版本 SHA-256 `50fbdf6ce8782ce0d1f4c1d398793016fe1728ef81e74f8f4e0923a3aa65efda`，完整 unified diff 存于本地 `review-n20-n35-waveC.json`。
  - RED 前期夹具修正诚实记录：phaseB-wC-red (compile error in test: 2 writeFile String vs ByteArray args) and phaseB-wC-red2 (fixture issues: zip placed inside deleted envA in 2 tests; missing parent MessageEntity rows causing FK constraint in test 3) did not produce clean business RED and are preserved separately.；phaseB-wC-red3 achieved 4/4 business assertion RED; to make RED and GREEN test files differ by strictly the N22 production entry call only, unified the post-assertion round-trip tail and re-ran RED on unmodified production source as phaseB-wC-red4 (4/4 assertion RED, 2.15s).；For N21 tests (3 of 4) RED and GREEN test files are byte-identical. For N22 test, RED runs the pre-fix UI call sequence restoreFullMigration(..., destWs=filesDir/workspace-full-migrated-*) and fails on real default FileListTool() not seeing probe.txt; GREEN replaces only those 3 lines with the new production entry FullMigrationEngine.restoreFullMigrationToDefaultWorkspace(...) (exact unified diff recorded above).
  - GREEN（日志目录 ['phaseB-wC-green2', 'phaseB-wC-green-extra']，`--expect-pass`）：新增 4 项 RED 测试全部转绿 + 4 项 GREEN-only 守卫全过；连同迁移严格校验、备份回滚、Wave A 用例、队列回归合计 **18 个设备测试类 97 项**，以及 Room 迁移矩阵/备份对话框/加密备份与草稿恢复 JVM **3 个 JVM 测试类 12 项**全部通过。
  - GREEN 编译修正记录：phaseB-wC-green failed assemble due to local val extEntries scope inside ZipOutputStream.use; moved declaration outside use (production-only variable scope fix, no test changes), re-ran as phaseB-wC-green2 -> all pass.
- **N21/N22 跨设备与文件工具验收口径**：测试在两个彼此隔离的模拟目录环境中执行，导出完整迁移包后先物理删除模拟源设备 A 整个目录再恢复到全新空库与目标 filesDir；逐项核对聊天附件、导入附件（含中文展示名原样保留）、快照附件清单（`decodeAttachmentStampsOrThrow` 与 SHA-256 核对）、持久草稿（`deserializeStagedDetailed` 的 `missingNames` 为空）与定时任务持久副本（`parseAttachmentRefsStrict` 且落在目标 `scheduled-drafts` 根下）；缺二进制或等长字节篡改包在 `verifyFullMigration` 与 `restoreFullMigration` 双层拒绝且目标库/工作区零改动。N22 用默认无参 `FileListTool()`/`FileReadTool()`/`FileWriteTool()` 完成「列出 → 读取 → 修改 → 以默认 `filesDir/workspace` 再次完整导出 → 新环境再次恢复」闭环，旧目标工作区同名文件不混入，非空旧默认工作区整体改名保留并在结果中给出路径。
  - **全量首轮捕获的旧测试夹具契约冲突闭环（如实记录）**：第一轮对代码提交 `7c25afa` 的干净构建通过（JVM 310 项 0 失败、Lint 0 Error），全量隔离仪器首轮 **82/83 个测试类一次通过（通过 395/396 项）；唯一未通过的 `Round3DebugAndEstimatorPerfInstrumentedTest.appContainerStartupRecoveryMovesStaleReservedToReconcilablePendingReview` 独立复跑仍失败。根因是该旧夹具默认 `PRICED` 但价格快照为 null，期望 `reconcileAttempt` 按 0 元结算成功——这正是 N32 要求拒绝的异常路径（N32 专项测试类同轮 8/8 通过）。保留 N32 生产防护不变（缺快照 `PRICED` 仍留待核对，UI 另有手填账单金额与显式确认零费用人工通道），仅将旧夹具默认改为带有效价格快照的真实 `PRICED` 行，提交 `d7054ec116ded9532a1424333be0af8fcef5472c`（仅改 1 个测试源文件与 `CHANGELOG.md`，已推送核对远端一致）。定向 `Round3DebugAndEstimatorPerfInstrumentedTest`（6 项）与 `V87WaveAExistingApiRedTest`（8 项）14/14 全过后，在新提交 `d7054ec` 上**重新从头完整执行**干净 `git archive` 无缓存构建与全新目录全量隔离仪器复验（本节 5.1/5.2 即为第二轮全新全量结果，未沿用首轮通过类；首轮汇总副本与失败原始日志保留在本地 `full-instrumented-review3-final/` 和 `review3-full-run-round1.json`）。
- **候选点 R2–R4 未列入本次选定范围的边界说明（如实交代，不冒充已改）**：
  - R2（15 分钟审批超时后续队列暂停）：属于既定防误扣费的产品安全策略，非代码缺陷，本次保持该安全暂停语义。
  - R3（队列同 position 排序不确定）：现有 DAO 查询已带确定性兜底排序 `ORDER BY position ASC, createdAt ASC, id ASC`；且 Wave A 已将队列位置分配与快照写入放进同一 Room 事务消除并发重号来源。
  - R4（工具副作用中途进程终止）：现有代码已具备 `file_operations` 写前哈希快照、非终态运行恢复为中断且绝不自动重发等缓解；审查设想的完整逐工具操作状态账本表会新增数据表，违反本项目 Room v11 不加表硬约束且超出本次选定范围，留作后续架构评估项。
  - **本轮全量首轮 UI 超时与复跑稳定性实测（如实记录，不写成首轮全过）**：本轮全量隔离仪器首轮一次通过 82/83 类；首轮未一次通过的类 ['com.example.dalyoko.harness.V81AcceptanceAndSearchIntegrationTest'] 在独立 `pm clear` 复跑中全部通过（复跑通过类数 1），最终覆盖 **83/83** 个测试类、类内 OK 计数 **396** 项。具体地，`V81AcceptanceAndSearchIntegrationTest.bug11_addExternalItemViaUiPreservesOriginalKeywordsMinCharsAndFailureCount` 首轮在等待验收卡状态文案时出现 `ComposeTimeoutException: Condition still not satisfied after 5000 ms`（首轮该类耗时 24.39 s，高于该类复跑与单独复测约 17.6–18.7 s 的常态耗时，属连续全量负载下首屏渲染超时，非业务断言错误）；复跑 10/10 通过（17.57 s），随后在同一隔离构建上连续 3 次独立复测该类均 10/10 通过（耗时分别约 18.36、18.67、18.26 s，日志目录 phaseB-v81-stability-1/2/3）。本报告不将复跑通过写成首轮全过。
- **最终代码提交的干净树与全量隔离复验（本节数字由脚本直接读取当前 JSON 生成）**：代码提交 `d7054ec116ded9532a1424333be0af8fcef5472c`（`app/` 树 `c812140845a0c50fba2bef3be53053ab35ba3f65`），干净 `git archive` 目录禁用构建缓存运行 `testDebugUnitTest assembleDebug assembleRelease lintDebug` 通过，JVM **310** 项（失败 0、错误 0）、Lint Error **0**；全量隔离仪器枚举 **83** 个测试类，首轮一次通过 **82/83** 个测试类；首轮未通过的 1 个类为 ['com.example.dalyoko.harness.V81AcceptanceAndSearchIntegrationTest']，全部首轮结束后逐类再次 `pm clear` 并在全新独立进程复跑，复跑通过 1 个类，最终覆盖通过 **83/83** 个测试类（复跑与首轮分开如实记录，不冒充首轮全过）。 最终通过类覆盖测试项计数见第五节 5.2。
